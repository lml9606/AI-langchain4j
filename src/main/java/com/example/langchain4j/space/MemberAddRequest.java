package com.example.langchain4j.space;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 企业成员添加请求。
 */
public record MemberAddRequest(
        @NotBlank(message = "username 不能为空")
        @Size(max = 64, message = "username 长度不能超过 64")
        String username,
        Long departmentId,
        @NotBlank(message = "role 不能为空")
        @Pattern(regexp = "USER|SUPPORT|ADMIN", message = "role 只允许 USER/SUPPORT/ADMIN")
        String role) {
}
