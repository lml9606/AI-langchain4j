package com.example.langchain4j.skill;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 企业 Skill 授权请求；principalId 为用户账号、部门 ID 或角色编码。
 */
public record SkillGrantRequest(
        @NotBlank(message = "principalType 不能为空")
        @Pattern(regexp = "USER|DEPARTMENT|ROLE", message = "principalType 非法")
        String principalType,
        @NotBlank(message = "principalId 不能为空")
        @Size(max = 64, message = "principalId 长度不能超过 64")
        String principalId,
        Boolean enabled) {
}
