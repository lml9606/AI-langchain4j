package com.example.langchain4j.business.merchant;

import com.example.langchain4j.auth.security.RequireRole;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 商户管理接口：仅管理员可维护商户主数据和客服查询范围。
 */
@RestController
@RequestMapping("/api/merchants")
@RequireRole(UserRole.ADMIN)
public class MerchantController {

    private final MerchantService merchantService;

    /** 注入商户服务。 */
    public MerchantController(MerchantService merchantService) {
        this.merchantService = merchantService;
    }

    /** 查询全部商户。 */
    @GetMapping
    public ApiResponse<List<Merchant>> list() {
        return ApiResponse.success(merchantService.list());
    }

    /** 创建商户并绑定数据归属用户。 */
    @PostMapping
    public ApiResponse<Merchant> create(@Valid @RequestBody MerchantRequest request) {
        return ApiResponse.success(merchantService.create(request, UserContext.require()));
    }

    /** 更新商户展示信息、归属用户和状态。 */
    @PutMapping("/{merchantNo}")
    public ApiResponse<Merchant> update(@PathVariable String merchantNo,
                                        @Valid @RequestBody MerchantRequest request) {
        return ApiResponse.success(
                merchantService.update(merchantNo, request, UserContext.require()));
    }

    /** 授予或撤销客服对指定商户的查询范围。 */
    @PostMapping("/{merchantNo}/support-access")
    public ApiResponse<Void> supportAccess(
            @PathVariable String merchantNo,
            @Valid @RequestBody SupportMerchantAccessRequest request) {
        merchantService.updateSupportAccess(merchantNo, request, UserContext.require());
        return ApiResponse.success();
    }
}
