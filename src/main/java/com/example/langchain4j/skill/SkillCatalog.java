package com.example.langchain4j.skill;

import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;
import com.example.langchain4j.common.util.JsonUtil;
import com.example.langchain4j.config.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 运行时 Skill 目录：只读取 ACTIVE Skill 的 PUBLISHED 当前版本。
 *
 * 使用短 TTL 本地缓存降低每个请求的数据库开销；发布、停用、恢复和回滚后主动失效当前实例，
 * 多实例最终在配置的短 TTL 内收敛。
 */
@Slf4j
@Component
public class SkillCatalog {

    private final SkillMapper skillMapper;
    private final AgentProperties properties;
    private final Object cacheLock = new Object();
    private volatile CachedCatalog cachedCatalog;

    /** 注入持久层与运行配置。 */
    public SkillCatalog(SkillMapper skillMapper, AgentProperties properties) {
        this.skillMapper = skillMapper;
        this.properties = properties;
    }

    /**
     * 能力：返回当前角色可见的全部已发布 Skill 快照。
     *
     * @param role 当前 JWT 角色
     * @return 角色可用的 Skill；目录关闭、角色为空或无发布版本时返回空列表
     */
    public List<SkillRuntime> activeForRole(String role) {
        if (!properties.getSkill().isEnabled() || role == null || role.isBlank()) {
            return List.of();
        }
        return catalog().stream().filter(skill -> skill.allowsRole(role)).toList();
    }

    /**
     * 能力：按稳定编码加载当前已发布版本，并校验 checksum。
     *
     * @param skillCode Skill 编码
     * @return 不可变运行时快照
     * @throws BizException Skill 停用、无发布版本或快照损坏时抛出
     */
    public SkillRuntime requirePublished(String skillCode) {
        AgentSkill skill = skillMapper.selectByCode(skillCode);
        if (skill == null || !"ACTIVE".equals(skill.getRuntimeStatus())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Skill 不存在或已停用: " + skillCode);
        }
        if (skill.getCurrentVersionId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Skill 没有已发布版本: " + skillCode);
        }
        AgentSkillVersion version = skillMapper.selectVersionById(skill.getCurrentVersionId());
        return runtime(skill, version);
    }

    /**
     * 能力：按编码和精确版本主键加载已发布快照，供 checkpoint 恢复和单轮版本固定使用。
     *
     * @param skillCode Skill 编码
     * @param versionId 不可变版本主键
     * @return 指定版本快照
     * @throws BizException 版本不存在、未发布或 checksum 不一致时抛出
     */
    public SkillRuntime requireVersion(String skillCode, long versionId) {
        AgentSkill skill = skillMapper.selectByCode(skillCode);
        if (skill == null || !"ACTIVE".equals(skill.getRuntimeStatus())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Skill 不存在或已停用: " + skillCode);
        }
        AgentSkillVersion version = skillMapper.selectVersionById(versionId);
        if (version == null || !version.getSkillId().equals(skill.getId())) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "Skill 版本不属于当前 Skill: " + versionId);
        }
        return runtime(skill, version);
    }

    /** 主动清空当前实例目录缓存。 */
    public void invalidate() {
        synchronized (cacheLock) {
            cachedCatalog = null;
        }
    }

    /** 返回短 TTL 目录；缓存失效时批量读取当前 ACTIVE Skill 和当前版本。 */
    private List<SkillRuntime> catalog() {
        CachedCatalog current = cachedCatalog;
        long now = System.currentTimeMillis();
        if (current != null && now - current.loadedAt() < cacheTtlMs()) {
            return current.skills();
        }
        synchronized (cacheLock) {
            current = cachedCatalog;
            if (current != null && now - current.loadedAt() < cacheTtlMs()) {
                return current.skills();
            }
            List<SkillRuntime> loaded = new ArrayList<>();
            List<AgentSkill> skills = skillMapper.selectAll();
            if (skills != null) {
                for (AgentSkill skill : skills) {
                    if (!"ACTIVE".equals(skill.getRuntimeStatus()) || skill.getCurrentVersionId() == null) {
                        continue;
                    }
                    try {
                        AgentSkillVersion version = skillMapper.selectVersionById(skill.getCurrentVersionId());
                        loaded.add(runtime(skill, version));
                    } catch (Exception e) {
                        // 单个快照损坏不能污染其他 Skill；运行时选择会继续排除该 Skill。
                        log.error("[skill] skip corrupt skill, code={}, reason={}",
                                skill.getSkillCode(), e.getMessage());
                    }
                }
            }
            List<SkillRuntime> immutable = List.copyOf(loaded);
            cachedCatalog = new CachedCatalog(now, immutable);
            return immutable;
        }
    }

    /** 校验版本状态和 checksum 后构造运行时快照。 */
    private SkillRuntime runtime(AgentSkill skill, AgentSkillVersion version) {
        if (version == null || !"PUBLISHED".equals(version.getStatus())) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "Skill 当前指针未指向已发布版本: " + skill.getSkillCode());
        }
        String actual = sha256(version.getManifestJson());
        if (!actual.equalsIgnoreCase(version.getManifestChecksum())) {
            throw new BizException(ErrorCode.INTERNAL_ERROR,
                    "Skill 快照校验失败: " + skill.getSkillCode());
        }
        SkillWorkflowType workflow = SkillWorkflowType.parse(version.getWorkflowType());
        if (workflow == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR,
                    "Skill 工作流未注册: " + version.getWorkflowType());
        }
        SkillManifest manifest;
        try {
            manifest = JsonUtil.fromJson(version.getManifestJson(), SkillManifest.class);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR,
                    "Skill manifest 无法解析: " + skill.getSkillCode(), e);
        }
        return new SkillRuntime(skill.getId(), skill.getSkillCode(), skill.getName(),
                version.getId(), version.getVersion(), workflow, manifest, actual,
                skill.getScopeType(), skill.getSpaceScope(),
                skill.getOwnerTenantId(), skill.getOwnerUserId());
    }

    /**
     * 计算 UTF-8 文本 SHA-256。
     *
     * @param text manifest 原文
     * @return 64 位小写十六进制摘要
     */
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    /** 当前配置的缓存 TTL 毫秒数，至少 1 秒。 */
    private long cacheTtlMs() {
        return Math.max(1, properties.getSkill().getCacheTtlSeconds()) * 1000L;
    }

    /** 目录短缓存。 */
    private record CachedCatalog(long loadedAt, List<SkillRuntime> skills) {
    }
}
