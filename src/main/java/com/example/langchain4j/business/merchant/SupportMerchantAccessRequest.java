package com.example.langchain4j.business.merchant;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 客服商户授权请求；enabled=false 表示撤销授权。
 */
public record SupportMerchantAccessRequest(
        @NotBlank(message = "supportUserId 不能为空")
        @Size(max = 64, message = "supportUserId 长度不能超过 64")
        String supportUserId,
        @NotNull(message = "enabled 不能为空")
        Boolean enabled) {
}
