package com.example.langchain4j.space;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 企业空间创建请求。
 */
public record BusinessTenantCreateRequest(
        @NotBlank(message = "tenantCode 不能为空")
        @Pattern(regexp = "[a-z][a-z0-9_-]{2,63}", message = "tenantCode 格式非法")
        String tenantCode,
        @NotBlank(message = "name 不能为空")
        @Size(max = 128, message = "name 长度不能超过 128")
        String name) {
}
