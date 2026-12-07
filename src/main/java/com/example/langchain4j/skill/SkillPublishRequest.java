package com.example.langchain4j.skill;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 发布 Skill 新版本请求。
 *
 * 服务端会重新校验工作流、角色和工具；客户端不能直接提交可执行代码。
 */
public record SkillPublishRequest(
        @NotBlank(message = "workflowType 不能为空")
        String workflowType,
        @NotBlank(message = "routingDescription 不能为空")
        @Size(max = 1000, message = "routingDescription 长度不能超过 1000")
        String routingDescription,
        @NotEmpty(message = "examples 不能为空")
        List<@Size(max = 500) String> examples,
        @NotEmpty(message = "allowedRoles 不能为空")
        List<String> allowedRoles,
        @NotEmpty(message = "allowedTools 不能为空")
        List<String> allowedTools,
        @NotBlank(message = "systemInstruction 不能为空")
        @Size(max = 8000, message = "systemInstruction 长度不能超过 8000")
        String systemInstruction,
        @Size(max = 512, message = "reason 长度不能超过 512")
        String reason) {
}
