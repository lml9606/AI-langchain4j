package com.example.langchain4j.business.merchant;

import com.example.langchain4j.auth.UserMapper;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.space.SpaceService;
import com.example.langchain4j.space.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/** 商户跨用户访问授权测评。 */
@ExtendWith(MockitoExtension.class)
class MerchantServiceTest {

    @Mock
    private MerchantMapper merchantMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private SpaceService spaceService;

    private MerchantService service;
    private Merchant merchant;
    private Tenant tenant;

    /** 构造有效商户与真实授权服务。 */
    @BeforeEach
    void setUp() {
        service = new MerchantService(merchantMapper, userMapper, spaceService);
        tenant = new Tenant();
        tenant.setId(1L);
        tenant.setTenantCode("acme");
        tenant.setSpaceType("BUSINESS");
        tenant.setStatus("ACTIVE");
        when(spaceService.requireCurrentBusinessTenant()).thenReturn(tenant);
        merchant = new Merchant();
        merchant.setId(1L);
        merchant.setTenantId(1L);
        merchant.setMerchantNo("M001");
        merchant.setMerchantName("测试商户");
        merchant.setOwnerUserId("merchant-user");
        merchant.setStatus("ACTIVE");
    }

    /** 管理员可以查询所有有效商户。 */
    @Test
    void adminCanQueryAnyActiveMerchant() {
        when(merchantMapper.selectByNo(1L, "M001")).thenReturn(merchant);

        assertThat(service.requireAuthorizedMerchant("m001", "admin", "ADMIN"))
                .isSameAs(merchant);
    }

    /** 客服只有显式授权时才能查询。 */
    @Test
    void supportRequiresExplicitMerchantScope() {
        when(merchantMapper.selectByNo(1L, "M001")).thenReturn(merchant);
        when(merchantMapper.countEnabledSupportScope("support-1", 1L)).thenReturn(1);

        assertThat(service.requireAuthorizedMerchant("M001", "support-1", "SUPPORT"))
                .isSameAs(merchant);
    }

    /** 未授权的客服必须被拒绝。 */
    @Test
    void unauthorizedSupportIsRejected() {
        when(merchantMapper.selectByNo(1L, "M001")).thenReturn(merchant);
        when(merchantMapper.countEnabledSupportScope("support-1", 1L)).thenReturn(0);

        assertThatThrownBy(() ->
                service.requireAuthorizedMerchant("M001", "support-1", "SUPPORT"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未获该商户查询授权");
    }

    /** 普通用户不能使用跨商户查询入口。 */
    @Test
    void normalUserCannotQueryMerchant() {
        when(merchantMapper.selectByNo(1L, "M001")).thenReturn(merchant);

        assertThatThrownBy(() ->
                service.requireAuthorizedMerchant("M001", "user-1", "USER"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权查询其他商户");
    }

    /** 停用商户即使管理员也不能查询。 */
    @Test
    void disabledMerchantIsRejected() {
        merchant.setStatus("DISABLED");
        when(merchantMapper.selectByNo(1L, "M001")).thenReturn(merchant);

        assertThatThrownBy(() ->
                service.requireAuthorizedMerchant("M001", "admin", "ADMIN"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("商户已停用");
    }
}
