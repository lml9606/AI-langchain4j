package com.example.langchain4j.skill;

/**
 * 运行时 Skill 快照：只包含一次请求执行所需的稳定字段。
 *
 * 该对象来自已发布版本，创建后不随管理员后续编辑变化。
 */
public record SkillRuntime(long skillId,
                           String skillCode,
                           String name,
                           long versionId,
                           int version,
                           SkillWorkflowType workflowType,
                           SkillManifest manifest,
                           String checksum,
                           String scopeType,
                           String spaceScope,
                           Long ownerTenantId,
                           String ownerUserId) {

    /**
     * 判断当前清单是否允许指定角色使用。
     *
     * @param role 当前 JWT 角色
     * @return true 表示角色在允许列表中
     */
    public boolean allowsRole(String role) {
        String normalized = role == null ? "" : role.trim().toUpperCase();
        return !normalized.isBlank() && manifest.allowedRoles().contains(normalized);
    }

    /**
     * 判断当前清单是否允许指定工具。
     *
     * @param toolName 工具名
     * @return true 表示工具在 Skill 白名单中
     */
    public boolean allowsTool(String toolName) {
        return toolName != null && manifest.allowedTools().contains(toolName);
    }
}
