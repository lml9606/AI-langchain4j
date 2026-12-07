package com.example.langchain4j.skill;

import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;
import com.example.langchain4j.common.util.JsonUtil;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.space.SpaceType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Skill 配置服务：创建身份、发布不可变版本、停用、恢复和回滚。
 *
 * 版本发布只接受代码中已注册的工作流和工具；任何未知值都会在事务写入前拒绝。
 */
@Service
public class SkillService {

    private static final Set<String> ALLOWED_ROLES = Set.of("SUPPORT", "ADMIN");
    private final SkillMapper skillMapper;
    private final SkillCatalog skillCatalog;

    /** 注入持久层和运行时目录，所有变更在事务提交后主动失效缓存。 */
    public SkillService(SkillMapper skillMapper, SkillCatalog skillCatalog) {
        this.skillMapper = skillMapper;
        this.skillCatalog = skillCatalog;
    }

    /** 查询全部 Skill 身份信息。 */
    public List<AgentSkill> list() {
        List<AgentSkill> skills = skillMapper.selectAll();
        return skills == null ? List.of() : skills;
    }

    /** 查询 Skill 详情，不存在返回 404。 */
    public AgentSkill get(String skillCode) {
        AgentSkill skill = skillMapper.selectByCode(skillCode);
        if (skill == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "Skill 不存在: " + skillCode);
        }
        return skill;
    }

    /** 查询 Skill 全部历史版本。 */
    public List<AgentSkillVersion> versions(String skillCode) {
        AgentSkill skill = get(skillCode);
        List<AgentSkillVersion> versions = skillMapper.selectVersions(skill.getId());
        return versions == null ? List.of() : versions;
    }

    /**
     * 能力：创建 Skill 稳定身份。
     *
     * @param request 编码、名称和说明
     * @param operator 管理员
     * @return 创建后的 Skill
     */
    @Transactional(rollbackFor = Exception.class)
    public AgentSkill create(SkillCreateRequest request, String operator) {
        requirePlatformAdmin();
        String code = request.skillCode().trim().toLowerCase(Locale.ROOT);
        AgentSkill skill = new AgentSkill();
        skill.setSkillCode(code);
        skill.setName(request.name().trim());
        skill.setDescription(request.description() == null ? "" : request.description().trim());
        skill.setRuntimeStatus("ACTIVE");
        skill.setScopeType("SYSTEM");
        skill.setSpaceScope("BUSINESS");
        skill.setCreatedBy(operator);
        skill.setUpdatedBy(operator);
        if (skillMapper.insertSkill(skill) == 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Skill 编码已存在: " + code);
        }
        AgentSkill created = skillMapper.selectByCode(code);
        audit(created.getId(), null, "CREATE", "", "", operator,
                "创建 Skill 身份", null);
        invalidateAfterCommit();
        return created;
    }

    /**
     * 能力：校验并发布新的不可变 Skill 版本。
     *
     * @param skillCode Skill 编码
     * @param request 版本清单
     * @param operator 发布管理员
     * @return 新发布版本
     */
    @Transactional(rollbackFor = Exception.class)
    public AgentSkillVersion publish(String skillCode, SkillPublishRequest request, String operator) {
        return publish(skillCode, request, operator, null);
    }

    /**
     * 能力：带幂等键发布 Skill 版本。
     *
     * 相同幂等键重复调用返回首次发布版本，不生成新版本。
     */
    @Transactional(rollbackFor = Exception.class)
    public AgentSkillVersion publish(String skillCode, SkillPublishRequest request,
                                     String operator, String idempotencyKey) {
        requirePlatformAdmin();
        AgentSkill skill = requireSkillForUpdate(skillCode);
        String key = idempotencyKey == null || idempotencyKey.isBlank()
                ? null : idempotencyKey.trim();
        if (key != null && key.length() > 128) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Idempotency-Key 长度不能超过 128");
        }
        SkillManifest manifest = validateAndBuild(skill, request);
        String manifestJson = JsonUtil.toJson(manifest);
        String checksum = SkillCatalog.sha256(manifestJson);
        if (key != null) {
            SkillAudit existing = skillMapper.selectAuditByIdempotencyKey(key);
            if (existing != null) {
                if (!existing.getSkillId().equals(skill.getId()) || existing.getVersionId() == null
                        || !checksum.equalsIgnoreCase(existing.getAfterChecksum())) {
                    throw new BizException(ErrorCode.BAD_REQUEST,
                            "幂等键已被其他发布内容使用");
                }
                return skillMapper.selectVersionById(existing.getVersionId());
            }
        }
        Integer maxVersion = skillMapper.selectMaxVersion(skill.getId());
        int nextVersion = maxVersion == null ? 1 : maxVersion + 1;

        AgentSkillVersion version = new AgentSkillVersion();
        version.setSkillId(skill.getId());
        version.setVersion(nextVersion);
        version.setStatus("PUBLISHED");
        version.setWorkflowType(request.workflowType().trim().toUpperCase(Locale.ROOT));
        version.setManifestJson(manifestJson);
        version.setManifestChecksum(checksum);
        version.setPublishedBy(operator);
        version.setPublishedAt(OffsetDateTime.now());
        if (skillMapper.insertVersion(version) == 0) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "Skill 版本写入失败");
        }
        AgentSkillVersion created = skillMapper.selectVersion(skill.getId(), nextVersion);

        String beforeChecksum = currentChecksum(skill);
        if (skillMapper.updateCurrentVersion(skill.getId(), created.getId(), created.getVersion(),
                operator) == 0) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "Skill 当前版本更新失败");
        }
        audit(skill.getId(), created.getId(), "PUBLISH", beforeChecksum, checksum,
                operator, safeReason(request.reason()), key);
        invalidateAfterCommit();
        return created;
    }

    /**
     * 能力：停用整个 Skill；新请求不再加载，历史版本仍保留。
     */
    @Transactional(rollbackFor = Exception.class)
    public AgentSkill disable(String skillCode, String reason, String operator) {
        requirePlatformAdmin();
        AgentSkill skill = requireSkillForUpdate(skillCode);
        if (skillMapper.updateRuntimeStatus(skill.getId(), "DISABLED", operator) == 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "Skill 不存在: " + skillCode);
        }
        audit(skill.getId(), skill.getCurrentVersionId(), "DISABLE",
                currentChecksum(skill), currentChecksum(skill), operator, safeReason(reason), null);
        invalidateAfterCommit();
        return skillMapper.selectByCode(skillCode);
    }

    /** 能力：恢复整个 Skill 运行。 */
    @Transactional(rollbackFor = Exception.class)
    public AgentSkill enable(String skillCode, String reason, String operator) {
        requirePlatformAdmin();
        AgentSkill skill = requireSkillForUpdate(skillCode);
        if (skillMapper.updateRuntimeStatus(skill.getId(), "ACTIVE", operator) == 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "Skill 不存在: " + skillCode);
        }
        audit(skill.getId(), skill.getCurrentVersionId(), "ENABLE",
                currentChecksum(skill), currentChecksum(skill), operator, safeReason(reason), null);
        invalidateAfterCommit();
        return skillMapper.selectByCode(skillCode);
    }

    /**
     * 能力：回滚到指定已发布历史版本，只切换当前指针。
     */
    @Transactional(rollbackFor = Exception.class)
    public AgentSkill rollback(String skillCode, int versionNo, String reason, String operator) {
        requirePlatformAdmin();
        AgentSkill skill = requireSkillForUpdate(skillCode);
        AgentSkillVersion target = skillMapper.selectVersion(skill.getId(), versionNo);
        if (target == null || !"PUBLISHED".equals(target.getStatus())) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "目标版本不存在或不是 PUBLISHED: " + versionNo);
        }
        String beforeChecksum = currentChecksum(skill);
        if (skillMapper.updateCurrentVersion(skill.getId(), target.getId(), target.getVersion(),
                operator) == 0) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "Skill 回滚指针更新失败");
        }
        audit(skill.getId(), target.getId(), "ROLLBACK", beforeChecksum,
                target.getManifestChecksum(), operator, safeReason(reason), null);
        invalidateAfterCommit();
        return skillMapper.selectByCode(skillCode);
    }

    /**
     * 校验工作流、角色和工具后构造规范化清单。
     */
    private SkillManifest validateAndBuild(AgentSkill skill, SkillPublishRequest request) {
        SkillWorkflowType workflow = SkillWorkflowType.parse(request.workflowType());
        if (workflow == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "未注册的 workflowType");
        }
        if (workflow != SkillWorkflowType.MERCHANT_QUOTA_DIAGNOSIS) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "当前版本只支持 MERCHANT_QUOTA_DIAGNOSIS 工作流");
        }
        List<String> roles = request.allowedRoles().stream()
                .filter(value -> value != null && !value.isBlank())
                .map(value -> value.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
        if (roles.isEmpty() || !ALLOWED_ROLES.containsAll(roles)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "allowedRoles 只允许 SUPPORT 或 ADMIN");
        }
        List<String> tools = request.allowedTools().stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (!List.of(SkillConstants.TOOL_DIAGNOSE_MERCHANT_QUOTA_USAGE).equals(tools)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "当前 Skill 只允许 diagnose_merchant_quota_usage 工具");
        }
        if (request.examples().size() > 20) {
            throw new BizException(ErrorCode.BAD_REQUEST, "examples 最多 20 条");
        }
        return new SkillManifest(request.routingDescription(), request.examples(),
                roles, tools, request.systemInstruction());
    }

    /** 加锁查询 Skill；不存在返回 404。 */
    private AgentSkill requireSkillForUpdate(String skillCode) {
        AgentSkill skill = skillMapper.selectByCodeForUpdate(skillCode);
        if (skill == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "Skill 不存在: " + skillCode);
        }
        return skill;
    }

    /** 取当前版本 checksum；无当前版本返回空串。 */
    private String currentChecksum(AgentSkill skill) {
        if (skill.getCurrentVersionId() == null) {
            return "";
        }
        AgentSkillVersion version = skillMapper.selectVersionById(skill.getCurrentVersionId());
        return version == null ? "" : version.getManifestChecksum();
    }

    /** 写配置审计。 */
    private void audit(long skillId, Long versionId, String action, String beforeChecksum,
                       String afterChecksum, String operator, String reason, String idempotencyKey) {
        SkillAudit audit = new SkillAudit();
        audit.setSkillId(skillId);
        audit.setVersionId(versionId);
        audit.setAction(action);
        audit.setBeforeChecksum(beforeChecksum);
        audit.setAfterChecksum(afterChecksum);
        audit.setOperator(operator);
        audit.setReason(reason == null ? "" : reason);
        audit.setIdempotencyKey(idempotencyKey);
        skillMapper.insertAudit(audit);
    }

    /** 事务提交后清空当前实例 Skill 目录缓存，避免缓存与数据库指针不一致。 */
    private void invalidateAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            skillCatalog.invalidate();
                        }
                    });
        } else {
            skillCatalog.invalidate();
        }
    }

    /** 操作原因为空时写稳定默认值。 */
    private String safeReason(String reason) {
        return reason == null || reason.isBlank() ? "未填写原因" : reason.trim();
    }

    /** 系统 Skill 目录只允许个人空间中的平台管理员变更。 */
    private void requirePlatformAdmin() {
        if (!SpaceType.PERSONAL.name().equals(UserContext.spaceType())
                || !UserRole.ADMIN.name().equals(UserContext.role())) {
            throw new BizException(ErrorCode.FORBIDDEN, "系统 Skill 仅平台管理员可维护");
        }
    }
}
