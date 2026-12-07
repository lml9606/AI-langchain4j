package com.example.langchain4j.skill;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 创建 Skill 身份请求；版本内容由发布接口单独提交。
 */
public record SkillCreateRequest(
        @NotBlank(message = "skillCode 不能为空")
        @Pattern(regexp = "[a-z][a-z0-9_]{2,63}", message = "skillCode 必须为小写字母开头的 snake_case")
        String skillCode,
        @NotBlank(message = "name 不能为空")
        @Size(max = 128, message = "name 长度不能超过 128")
        String name,
        @Size(max = 1000, message = "description 长度不能超过 1000")
        String description) {
}
