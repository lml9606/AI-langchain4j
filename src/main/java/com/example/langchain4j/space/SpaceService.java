package com.example.langchain4j.space;

import com.example.langchain4j.auth.User;
import com.example.langchain4j.auth.UserMapper;
import com.example.langchain4j.auth.dto.LoginResponse;
import com.example.langchain4j.auth.security.JwtUtil;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;
import com.example.langchain4j.config.AuthProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 用户空间服务：维护个人空间、唯一企业空间、部门、成员和空间 Token。
 *
 * 业务表继续使用 user_id 隔离；个人空间主体为原用户名，企业空间主体为
 * b:tenantCode:username。这样既有个人数据无需迁移，同时企业空间数据天然隔离。
 */
@Slf4j
@Service
public class SpaceService {

    private final TenantMapper tenantMapper;
    private final UserMapper userMapper;
    private final JwtUtil jwtUtil;
    private final AuthProperties authProperties;

    /** 注入空间存储、用户存储和 JWT 签发器。 */
    public SpaceService(TenantMapper tenantMapper, UserMapper userMapper,
                        JwtUtil jwtUtil, AuthProperties authProperties) {
        this.tenantMapper = tenantMapper;
        this.userMapper = userMapper;
        this.jwtUtil = jwtUtil;
        this.authProperties = authProperties;
    }

    /**
     * 能力：确保用户具有个人空间，并签发个人空间登录 Token。
     *
     * @param user 已通过密码校验的用户
     * @return 个人空间登录响应
     */
    @Transactional(rollbackFor = Exception.class)
    public LoginResponse loginPersonal(User user) {
        Tenant personal = ensurePersonalTenant(user.getUsername());
        return issueToken(user.getUsername(), user.getUsername(), user.getRole(),
                personal.getTenantCode(), SpaceType.PERSONAL);
    }

    /** 查询用户可切换的所有空间。 */
    public List<SpaceView> listSpaces(String actorId) {
        ensurePersonalTenant(actorId);
        List<SpaceView> spaces = tenantMapper.selectSpacesByUser(actorId);
        return spaces == null ? List.of() : spaces;
    }

    /**
     * 能力：把个人或企业空间切换为新的空间 Token。
     *
     * @param actorId 真实登录账号
     * @param tenantCode 目标空间编码
     * @return 新空间 Token
     */
    public LoginResponse switchSpace(String actorId, String tenantCode) {
        User user = requireUser(actorId);
        Tenant tenant = tenantMapper.selectTenantByCode(tenantCode);
        if (tenant == null || !"ACTIVE".equals(tenant.getStatus())) {
            throw new BizException(ErrorCode.NOT_FOUND, "空间不存在或已停用");
        }
        if (SpaceType.PERSONAL.name().equals(tenant.getSpaceType())) {
            if (!actorId.equals(tenant.getOwnerUserId())) {
                throw new BizException(ErrorCode.FORBIDDEN, "无权进入该个人空间");
            }
            return issueToken(actorId, actorId, user.getRole(),
                    tenant.getTenantCode(), SpaceType.PERSONAL);
        }
        TenantMember member = tenantMapper.selectMember(tenant.getId(), actorId);
        if (member == null || !"ACTIVE".equals(member.getStatus())) {
            throw new BizException(ErrorCode.FORBIDDEN, "不是该企业成员");
        }
        return issueToken(businessSubject(tenant.getTenantCode(), actorId), actorId,
                member.getRoleCode(), tenant.getTenantCode(), SpaceType.BUSINESS);
    }

    /**
     * 能力：由平台管理员创建企业空间，并把创建者设为该企业管理员。
     */
    @Transactional(rollbackFor = Exception.class)
    public Tenant createBusinessTenant(BusinessTenantCreateRequest request, String actorId) {
        if (!SpaceType.PERSONAL.name().equals(UserContext.spaceType())
                || !UserRole.ADMIN.name().equals(UserContext.role())) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅平台管理员可在个人空间创建企业");
        }
        String code = request.tenantCode().trim().toLowerCase(Locale.ROOT);
        if (tenantMapper.selectTenantByCode(code) != null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "企业编码已存在: " + code);
        }
        if (tenantMapper.countOtherBusinessMembership(actorId, -1) > 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "当前用户已加入其他企业");
        }
        Tenant tenant = new Tenant();
        tenant.setTenantCode(code);
        tenant.setName(request.name().trim());
        tenant.setSpaceType(SpaceType.BUSINESS.name());
        tenant.setStatus("ACTIVE");
        if (tenantMapper.insertTenant(tenant) == 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "企业编码已存在: " + code);
        }
        Tenant created = tenantMapper.selectTenantByCode(code);
        tenantMapper.insertMember(created.getId(), actorId, null,
                UserRole.ADMIN.name(), actorId);
        log.info("[space] business tenant created, code={}, by={}", code, actorId);
        return created;
    }

    /** 能力：在当前企业空间创建部门，parentId 可构建部门树。 */
    public Department createDepartment(DepartmentCreateRequest request) {
        Tenant tenant = requireCurrentBusinessAdmin();
        Long parentId = request.parentId();
        if (parentId != null) {
            Department parent = tenantMapper.selectDepartment(parentId);
            if (parent == null || !tenant.getId().equals(parent.getTenantId())) {
                throw new BizException(ErrorCode.BAD_REQUEST, "父部门不属于当前企业");
            }
        }
        Department department = new Department();
        department.setTenantId(tenant.getId());
        department.setParentId(parentId);
        department.setDeptCode(request.deptCode().trim().toUpperCase(Locale.ROOT));
        department.setName(request.name().trim());
        department.setStatus("ACTIVE");
        tenantMapper.insertDepartment(department);
        return department;
    }

    /** 查询当前企业部门。 */
    public List<Department> departments() {
        Tenant tenant = requireCurrentBusinessAdmin();
        List<Department> list = tenantMapper.selectDepartments(tenant.getId());
        return list == null ? List.of() : list;
    }

    /**
     * 能力：在当前企业添加成员；第一阶段一个用户最多加入一个企业。
     */
    @Transactional(rollbackFor = Exception.class)
    public void addMember(MemberAddRequest request) {
        Tenant tenant = requireCurrentBusinessAdmin();
        User user = requireUser(request.username());
        if (request.departmentId() != null) {
            Department department = tenantMapper.selectDepartment(request.departmentId());
            if (department == null || !tenant.getId().equals(department.getTenantId())) {
                throw new BizException(ErrorCode.BAD_REQUEST, "部门不属于当前企业");
            }
        }
        if (tenantMapper.countOtherBusinessMembership(user.getUsername(), tenant.getId()) > 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "该用户已加入其他企业");
        }
        tenantMapper.insertMember(tenant.getId(), user.getUsername(),
                request.departmentId(), request.role().toUpperCase(Locale.ROOT),
                user.getUsername());
    }

    /**
     * 能力：返回当前企业空间；个人空间调用时拒绝。
     */
    public Tenant requireCurrentBusinessTenant() {
        if (!SpaceType.BUSINESS.name().equals(UserContext.spaceType())) {
            throw new BizException(ErrorCode.FORBIDDEN, "请在企业管理空间内操作");
        }
        Tenant tenant = tenantMapper.selectTenantByCode(UserContext.tenantId());
        if (tenant == null || !"ACTIVE".equals(tenant.getStatus())) {
            throw new BizException(ErrorCode.NOT_FOUND, "当前企业空间不存在或已停用");
        }
        return tenant;
    }

    /**
     * 能力：返回当前空间租户，个人空间也允许读取。
     */
    public Tenant currentTenant() {
        Tenant tenant = tenantMapper.selectTenantByCode(UserContext.tenantId());
        if (tenant == null || !"ACTIVE".equals(tenant.getStatus())) {
            throw new BizException(ErrorCode.NOT_FOUND, "当前空间不存在或已停用");
        }
        return tenant;
    }

    /** 当前用户在当前企业的成员关系。 */
    public TenantMember currentMember() {
        Tenant tenant = requireCurrentBusinessTenant();
        TenantMember member = tenantMapper.selectMember(tenant.getId(), UserContext.actorId());
        if (member == null || !"ACTIVE".equals(member.getStatus())) {
            throw new BizException(ErrorCode.FORBIDDEN, "当前企业成员关系已失效");
        }
        return member;
    }

    /** 查询指定用户是否为当前企业有效成员；非成员返回 null。 */
    public TenantMember findCurrentMember(String actorId) {
        Tenant tenant = requireCurrentBusinessTenant();
        TenantMember member = tenantMapper.selectMember(tenant.getId(), actorId);
        return member != null && "ACTIVE".equals(member.getStatus()) ? member : null;
    }

    /** 查询部门并确保它属于当前企业。 */
    public Department requireCurrentDepartment(long departmentId) {
        Tenant tenant = requireCurrentBusinessTenant();
        Department department = tenantMapper.selectDepartment(departmentId);
        if (department == null || !tenant.getId().equals(department.getTenantId())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "部门不属于当前企业");
        }
        return department;
    }

    /**
     * 能力：把企业成员账号转换为空间作用域主体。
     */
    public String businessSubject(String tenantCode, String actorId) {
        return "b:" + tenantCode + ":" + actorId;
    }

    /** 确保个人空间存在；并发创建时以数据库唯一约束和重查收敛。 */
    private Tenant ensurePersonalTenant(String actorId) {
        Tenant personal = tenantMapper.selectPersonalTenant(actorId);
        if (personal != null) {
            return personal;
        }
        Tenant created = new Tenant();
        created.setTenantCode("personal-" + UUID.randomUUID().toString().replace("-", ""));
        created.setName(actorId + "的个人空间");
        created.setSpaceType(SpaceType.PERSONAL.name());
        created.setOwnerUserId(actorId);
        created.setStatus("ACTIVE");
        tenantMapper.insertTenant(created);
        Tenant persisted = tenantMapper.selectPersonalTenant(actorId);
        if (persisted == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "个人空间创建失败");
        }
        tenantMapper.insertMember(persisted.getId(), actorId, null,
                requireUser(actorId).getRole(), null);
        return persisted;
    }

    /** 当前空间必须是企业管理员。 */
    private Tenant requireCurrentBusinessAdmin() {
        Tenant tenant = requireCurrentBusinessTenant();
        TenantMember member = currentMember();
        if (!UserRole.ADMIN.name().equals(member.getRoleCode())) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要企业管理员权限");
        }
        return tenant;
    }

    /** 按账号查询用户，不存在返回 400。 */
    private User requireUser(String username) {
        User user = userMapper.selectByUsername(username == null ? "" : username.trim());
        if (user == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "用户不存在: " + username);
        }
        return user;
    }

    /** 签发空间 Token；响应仍保持原 LoginResponse 结构。 */
    private LoginResponse issueToken(String subjectId, String actorId, String role,
                                     String tenantCode, SpaceType spaceType) {
        return new LoginResponse(
                jwtUtil.issue(subjectId, actorId, role, tenantCode, spaceType.name()),
                actorId, authProperties.getExpireHours(), role, tenantCode, spaceType.name());
    }
}
