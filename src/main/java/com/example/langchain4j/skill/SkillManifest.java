package com.example.langchain4j.skill;

import java.util.List;

/**
 * Skill 版本配置清单。
 *
 * 清单只描述路由、角色、工具和指令，不保存可执行代码。发布时会把清单规范化为
 * JSON 文本并绑定 SHA-256，运行时校验内容未被篡改。
 */
public record SkillManifest(String routingDescription,
                            List<String> examples,
                            List<String> allowedRoles,
                            List<String> allowedTools,
                            String systemInstruction) {

    /**
     * 归一化清单字段，保证缓存、审计和校验使用稳定值。
     */
    public SkillManifest {
        routingDescription = routingDescription == null ? "" : routingDescription.trim();
        examples = normalized(examples);
        allowedRoles = normalized(allowedRoles).stream()
                .map(String::toUpperCase)
                .distinct()
                .toList();
        allowedTools = normalized(allowedTools);
        systemInstruction = systemInstruction == null ? "" : systemInstruction.trim();
    }

    /**
     * 清洗字符串列表：去空白、去重并保持输入顺序。
     *
     * @param values 原始列表，可为空
     * @return 不可变清洗结果
     */
    private static List<String> normalized(List<String> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }
}
