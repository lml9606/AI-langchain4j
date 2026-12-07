package com.example.langchain4j.skill;

import com.example.langchain4j.auth.User;
import com.example.langchain4j.auth.UserMapper;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;
import com.example.langchain4j.space.SpaceService;
import com.example.langchain4j.space.SpaceType;
import com.example.langchain4j.space.Tenant;
import com.example.langchain4j.space.TenantMember;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 技能库服务：按当前空间、角色、部门和用户授权计算可安装技能。
 *
 * 技能定义保持唯一；安装只记录当前空间用户的启用关系。企业空间必须同时满足
 * Skill 范围、角色策略和用户/部门/角色授权，个人空间只允许系统或个人 Skill。
 */
@Slf4j
@Service
public class SkillLibraryService {

    private final SkillMapper skillMapper;
    private final SkillCatalog catalog;
    private final SkillGrantMapper grantMapper;
    private final SkillInstallMapper installMapper;
    private final SpaceService spaceService;
    private final UserMapper userMapper;

    /** 注入 Skill 目录、授权、安装和空间服务。 */
    public SkillLibraryService(SkillMapper skillMapper, SkillCatalog catalog,
                               SkillGrantMapper grantMapper, SkillInstallMapper installMapper,
                               SpaceService spaceService, UserMapper userMapper) {
        this.skillMapper = skillMapper;
        this.catalog = catalog;
        this.grantMapper = grantMapper;
        this.installMapper = installMapper;
        this.spaceService = spaceService;
        this.userMapper = userMapper;
    }

    /**
     * 能力：返回当前空间可安装的标准 Skill 列表，并标记是否已安装。
     */
    public List<SkillLibraryItem> library() {
        List<SkillRuntime> available = availableRuntimes();
        Set<Long> installedIds = installedSkillIds();
        return available.stream()
                .map(skill -> new SkillLibraryItem(
                        skill.skillCode(), skill.name(), skill.manifest().routingDescription(),
                        skill.manifest().routingDescription(), skill.version(),
                        skill.scopeType(), installedIds.contains(skill.skillId())))
                .toList();
    }

    /** 当前空间中已授权且已安装的 Skill，供图路由使用。 */
    public List<SkillRuntime> installedForRoute() {
        Set<Long> installedIds = installedSkillIds();
        return availableRuntimes().stream()
                .filter(skill -> installedIds.contains(skill.skillId()))
                .toList();
    }

    /**
     * 能力：把当前空间中可用的 Skill 安装给当前用户。
     */
    @Transactional(rollbackFor = Exception.class)
    public void install(String skillCode) {
        SkillRuntime skill = requireAvailable(skillCode);
        Tenant tenant = spaceService.currentTenant();
        installMapper.upsertInstall(tenant.getId(), UserContext.require(),
                skill.skillId(), skill.version());
        log.info("[skill-library] installed, subject={}, tenant={}, skill={}, version={}",
                UserContext.require(), tenant.getTenantCode(), skillCode, skill.version());
    }

    /** 能力：从当前空间卸载 Skill，不删除全局 Skill 和历史数据。 */
    @Transactional(rollbackFor = Exception.class)
    public void uninstall(String skillCode) {
        SkillRuntime skill = catalog.requirePublished(skillCode);
        Tenant tenant = spaceService.currentTenant();
        installMapper.setInstallStatus(tenant.getId(), UserContext.require(),
                skill.skillId(), "DISABLED");
        log.info("[skill-library] uninstalled, subject={}, tenant={}, skill={}",
                UserContext.require(), tenant.getTenantCode(), skillCode);
    }

    /** 判断当前用户是否已安装指定 Skill。 */
    public boolean isInstalled(SkillRuntime skill) {
        return installedSkillIds().contains(skill.skillId());
    }

    /**
     * 能力：企业管理员把 Skill 授权给用户、部门或角色。
     */
    @Transactional(rollbackFor = Exception.class)
    public void grant(String skillCode, SkillGrantRequest request) {
        Tenant tenant = spaceService.requireCurrentBusinessTenant();
        TenantMember admin = spaceService.currentMember();
        if (!"ADMIN".equals(admin.getRoleCode())) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要企业管理员权限");
        }
        AgentSkill skill = skillMapper.selectByCode(skillCode);
        if (skill == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "Skill 不存在: " + skillCode);
        }
        String type = request.principalType().trim().toUpperCase();
        String principalId = request.principalId().trim();
        validatePrincipal(type, principalId, tenant);
        grantMapper.upsertGrant(tenant.getId(), skill.getId(), type, principalId,
                request.enabled() == null || request.enabled(),
                UserContext.actorId());
        log.info("[skill-library] grant, tenant={}, skill={}, principal={}:{}, enabled={}",
                tenant.getTenantCode(), skillCode, type, principalId,
                request.enabled() == null || request.enabled());
    }

    /** 计算当前空间可安装的 Skill 运行时集合。 */
    private List<SkillRuntime> availableRuntimes() {
        List<SkillRuntime> roleSkills = catalog.activeForRole(UserContext.role());
        Tenant tenant = spaceService.currentTenant();
        if (SpaceType.PERSONAL.name().equals(UserContext.spaceType())) {
            String actor = UserContext.actorId();
            return roleSkills.stream()
                    .filter(skill -> "PERSONAL".equals(skill.spaceScope())
                            || "ALL".equals(skill.spaceScope()))
                    .filter(skill -> "SYSTEM".equals(skill.scopeType())
                            || ("PERSONAL".equals(skill.scopeType())
                            && actor.equals(skill.ownerUserId())))
                    .toList();
        }
        TenantMember member = spaceService.currentMember();
        Set<Long> granted = new HashSet<>(grantMapper.selectGrantedSkillIds(
                tenant.getId(), UserContext.actorId(), member.getDepartmentId(),
                member.getRoleCode()));
        return roleSkills.stream()
                .filter(skill -> "BUSINESS".equals(skill.spaceScope())
                        || "ALL".equals(skill.spaceScope()))
                .filter(skill -> "SYSTEM".equals(skill.scopeType())
                        || ("TENANT".equals(skill.scopeType())
                        && tenant.getId().equals(skill.ownerTenantId())))
                .filter(skill -> granted.contains(skill.skillId()))
                .toList();
    }

    /** 当前空间用户已安装的 Skill 主键。 */
    private Set<Long> installedSkillIds() {
        Tenant tenant = spaceService.currentTenant();
        return new HashSet<>(installMapper.selectActiveSkillIds(
                tenant.getId(), UserContext.require()));
    }

    /** 校验指定 Skill 在当前空间可用；不可用视为 403，不泄露不可见目录。 */
    private SkillRuntime requireAvailable(String skillCode) {
        return availableRuntimes().stream()
                .filter(skill -> skill.skillCode().equals(skillCode))
                .findFirst()
                .orElseThrow(() -> new BizException(ErrorCode.FORBIDDEN,
                        "当前空间未获得该 Skill 的安装授权"));
    }

    /** 校验授权主体存在且属于当前企业。 */
    private void validatePrincipal(String type, String principalId, Tenant tenant) {
        switch (type) {
            case "USER" -> {
                User user = userMapper.selectByUsername(principalId);
                if (user == null || spaceService.findCurrentMember(principalId) == null) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "授权用户不是当前企业成员");
                }
            }
            case "DEPARTMENT" -> {
                long departmentId;
                try {
                    departmentId = Long.parseLong(principalId);
                } catch (NumberFormatException e) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "部门授权 principalId 必须是数字 ID");
                }
                spaceService.requireCurrentDepartment(departmentId);
            }
            case "ROLE" -> {
                if (!Set.of("USER", "SUPPORT", "ADMIN").contains(principalId)) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "未知企业角色");
                }
            }
            default -> throw new BizException(ErrorCode.BAD_REQUEST, "未知授权主体类型");
        }
    }
}
