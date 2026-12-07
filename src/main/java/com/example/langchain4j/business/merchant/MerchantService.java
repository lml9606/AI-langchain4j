package com.example.langchain4j.business.merchant;

import com.example.langchain4j.auth.User;
import com.example.langchain4j.auth.UserMapper;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;
import com.example.langchain4j.space.SpaceService;
import com.example.langchain4j.space.Tenant;
import com.example.langchain4j.space.TenantMember;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

/**
 * 商户主数据与客服授权服务。
 *
 * 商户编号和归属用户由管理员维护；客服查询其他商户时，服务层先校验
 * 商户状态与客服授权范围，再返回可用于业务查询的 ownerUserId。
 */
@Slf4j
@Service
public class MerchantService {

    private final MerchantMapper merchantMapper;
    private final UserMapper userMapper;
    private final SpaceService spaceService;

    /** 注入商户与用户存储；服务不直接读取 HTTP 身份。 */
    public MerchantService(MerchantMapper merchantMapper, UserMapper userMapper,
                           SpaceService spaceService) {
        this.merchantMapper = merchantMapper;
        this.userMapper = userMapper;
        this.spaceService = spaceService;
    }

    /**
     * 能力：创建商户并绑定一个已存在的数据归属用户。
     *
     * @param request 商户信息
     * @param operator 创建管理员
     * @return 已创建商户
     * @throws BizException 编码重复、归属用户不存在或数据冲突时抛出
     */
    @Transactional(rollbackFor = Exception.class)
    public Merchant create(MerchantRequest request, String operator) {
        String merchantNo = normalizeMerchantNo(request.merchantNo());
        if (merchantNo.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "merchantNo 不能为空");
        }
        String ownerUserId = normalizeUser(request.ownerUserId());
        requireUser(ownerUserId, "商户归属用户不存在");
        Tenant tenant = spaceService.requireCurrentBusinessTenant();
        TenantMember ownerMember = spaceService.findCurrentMember(ownerUserId);
        if (ownerMember == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "商户归属用户不是当前企业成员");
        }
        if (merchantMapper.selectByNo(tenant.getId(), merchantNo) != null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "商户编号已存在: " + merchantNo);
        }
        Merchant merchant = new Merchant();
        merchant.setTenantId(tenant.getId());
        merchant.setMerchantNo(merchantNo);
        merchant.setMerchantName(request.merchantName().trim());
        merchant.setOwnerUserId(spaceService.businessSubject(tenant.getTenantCode(), ownerUserId));
        merchant.setStatus(normalizeStatus(request.status()));
        merchant.setCreatedBy(operator);
        merchant.setUpdatedBy(operator);
        int inserted;
        try {
            inserted = merchantMapper.insert(merchant);
        } catch (DataIntegrityViolationException e) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "商户创建冲突，请检查编号或归属用户");
        }
        if (inserted == 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "商户创建冲突，请检查编号或归属用户");
        }
        Merchant created = merchantMapper.selectByNo(tenant.getId(), merchantNo);
        log.info("[merchant] created, merchantNo={}, owner={}, by={}",
                merchantNo, ownerUserId, operator);
        return created;
    }

    /**
     * 能力：更新商户展示信息、归属用户和状态，不允许修改稳定商户编号。
     *
     * @param merchantNo 商户编号
     * @param request 更新内容
     * @param operator 操作管理员
     * @return 更新后的商户
     */
    @Transactional(rollbackFor = Exception.class)
    public Merchant update(String merchantNo, MerchantRequest request, String operator) {
        Tenant tenant = spaceService.requireCurrentBusinessTenant();
        Merchant existing = merchantMapper.selectByNoForUpdate(
                tenant.getId(), normalizeMerchantNo(merchantNo));
        if (existing == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "商户不存在: " + merchantNo);
        }
        String ownerUserId = normalizeUser(request.ownerUserId());
        requireUser(ownerUserId, "商户归属用户不存在");
        if (spaceService.findCurrentMember(ownerUserId) == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "商户归属用户不是当前企业成员");
        }
        existing.setMerchantName(request.merchantName().trim());
        existing.setOwnerUserId(spaceService.businessSubject(tenant.getTenantCode(), ownerUserId));
        existing.setStatus(normalizeStatus(request.status()));
        existing.setUpdatedBy(operator);
        int updated;
        try {
            updated = merchantMapper.update(existing);
        } catch (DataIntegrityViolationException e) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "商户归属用户已被其他商户使用");
        }
        if (updated == 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "商户不存在: " + merchantNo);
        }
        log.info("[merchant] updated, merchantNo={}, owner={}, status={}, by={}",
                existing.getMerchantNo(), ownerUserId, existing.getStatus(), operator);
        return merchantMapper.selectByNo(tenant.getId(), existing.getMerchantNo());
    }

    /** 查询全部商户，仅由管理员接口调用。 */
    public List<Merchant> list() {
        Tenant tenant = spaceService.requireCurrentBusinessTenant();
        List<Merchant> merchants = merchantMapper.selectAll(tenant.getId());
        return merchants == null ? List.of() : merchants;
    }

    /**
     * 能力：授予或撤销客服对指定商户的访问范围。
     *
     * @param merchantNo 商户编号
     * @param request 客服用户和启用状态
     * @param operator 操作管理员
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateSupportAccess(String merchantNo, SupportMerchantAccessRequest request,
                                    String operator) {
        Tenant tenant = spaceService.requireCurrentBusinessTenant();
        Merchant merchant = merchantMapper.selectByNoForUpdate(
                tenant.getId(), normalizeMerchantNo(merchantNo));
        if (merchant == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "商户不存在: " + merchantNo);
        }
        String supportUserId = normalizeUser(request.supportUserId());
        User support = requireUser(supportUserId, "客服用户不存在");
        TenantMember supportMember = spaceService.findCurrentMember(supportUserId);
        if (supportMember == null
                || !UserRole.SUPPORT.name().equalsIgnoreCase(supportMember.getRoleCode())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "指定用户不是 SUPPORT 角色");
        }
        String supportSubject = spaceService.businessSubject(
                tenant.getTenantCode(), support.getUsername());
        merchantMapper.upsertSupportScope(supportSubject, merchant.getId(),
                request.enabled(), operator);
        log.info("[merchant] support scope updated, support={}, merchantNo={}, enabled={}, by={}",
                supportUserId, merchant.getMerchantNo(), request.enabled(), operator);
    }

    /**
     * 能力：校验当前操作员是否可以查询指定商户。
     *
     * ADMIN 可查询全部有效商户；SUPPORT 仅可查询显式授权且启用的商户；其他角色拒绝。
     *
     * @param merchantNo 商户编号
     * @param operatorUserId 操作员用户
     * @param operatorRole 操作员角色
     * @return 通过校验的商户
     * @throws BizException 商户不存在、停用或操作员越权时抛出
     */
    public Merchant requireAuthorizedMerchant(String merchantNo, String operatorUserId,
                                              String operatorRole) {
        Tenant tenant = spaceService.requireCurrentBusinessTenant();
        Merchant merchant = merchantMapper.selectByNo(tenant.getId(),
                normalizeMerchantNo(merchantNo));
        if (merchant == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "商户不存在: " + merchantNo);
        }
        if (!"ACTIVE".equals(merchant.getStatus())) {
            throw new BizException(ErrorCode.FORBIDDEN, "商户已停用，不能查询");
        }
        UserRole role = UserRole.parse(operatorRole);
        if (role == UserRole.ADMIN) {
            return merchant;
        }
        if (role != UserRole.SUPPORT) {
            throw new BizException(ErrorCode.FORBIDDEN, "当前角色无权查询其他商户");
        }
        if (merchantMapper.countEnabledSupportScope(operatorUserId, merchant.getId()) == 0) {
            throw new BizException(ErrorCode.FORBIDDEN, "当前客服未获该商户查询授权");
        }
        return merchant;
    }

    /**
     * 查询并校验用户存在。
     *
     * @param userId 登录名
     * @param message 不存在时的用户可读错误
     * @return 用户实体
     */
    private User requireUser(String userId, String message) {
        User user = userMapper.selectByUsername(userId);
        if (user == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, message + ": " + userId);
        }
        return user;
    }

    /** 商户编号统一转大写并去空白，避免大小写产生两个逻辑相同商户。 */
    private String normalizeMerchantNo(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    /** 用户标识沿用登录名，仅去首尾空白。 */
    private String normalizeUser(String value) {
        return value == null ? "" : value.trim();
    }

    /** 状态只允许 ACTIVE/DISABLED，空值默认 ACTIVE。 */
    private String normalizeStatus(String value) {
        String status = value == null || value.isBlank() ? "ACTIVE" : value.trim().toUpperCase(Locale.ROOT);
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "商户状态只允许 ACTIVE 或 DISABLED");
        }
        return status;
    }
}
