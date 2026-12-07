package com.example.langchain4j.space;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 部门创建请求。
 */
public record DepartmentCreateRequest(
        @NotBlank(message = "deptCode 不能为空")
        @Pattern(regexp = "[A-Za-z0-9_-]{1,64}", message = "deptCode 格式非法")
        String deptCode,
        @NotBlank(message = "name 不能为空")
        @Size(max = 128, message = "name 长度不能超过 128")
        String name,
        Long parentId) {
}
