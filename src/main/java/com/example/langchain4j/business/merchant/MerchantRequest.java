package com.example.langchain4j.business.merchant;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 商户创建或更新请求。
 *
 * merchantNo 只在创建时生效；更新接口从路径读取编号，禁止修改稳定标识。
 */
public record MerchantRequest(
        @Size(max = 64, message = "merchantNo 长度不能超过 64")
        String merchantNo,
        @NotBlank(message = "merchantName 不能为空")
        @Size(max = 128, message = "merchantName 长度不能超过 128")
        String merchantName,
        @NotBlank(message = "ownerUserId 不能为空")
        @Size(max = 64, message = "ownerUserId 长度不能超过 64")
        String ownerUserId,
        @Size(max = 16, message = "status 长度不能超过 16")
        String status) {
}
