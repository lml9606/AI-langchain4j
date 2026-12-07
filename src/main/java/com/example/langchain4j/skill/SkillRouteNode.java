package com.example.langchain4j.skill;

import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.common.context.Allocation;
import com.example.langchain4j.common.context.BlockType;
import com.example.langchain4j.common.context.ContextAssembler;
import com.example.langchain4j.common.context.ContextBlock;
import com.example.langchain4j.common.context.ContextScene;
import com.example.langchain4j.common.metrics.AgentMetrics;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.llm.LlmGateway;
import com.example.langchain4j.llm.model.LlmRequest;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill 路由节点：从当前角色可见的已发布 Skill 中选择一个。
 *
 * 无候选时不调用模型并继续原通用链路；有候选时模型只能返回候选编码或 NONE。
 * 选中后加载不可变版本快照，并将编码、版本、工作流和 checksum 写入图状态。
 */
@Slf4j
@Component
public class SkillRouteNode implements NodeAction<WorkflowState> {

    private final SkillCatalog skillCatalog;
    private final SkillLibraryService skillLibraryService;
    private final SkillSearchService skillSearchService;
    private final LlmGateway llmGateway;
    private final PromptTemplateService promptTemplateService;
    private final ContextAssembler contextAssembler;
    private final AgentProperties properties;
    private final AgentMetrics metrics;

    /** 注入 Skill 目录、模型网关、提示词和预算装配器。 */
    public SkillRouteNode(SkillCatalog skillCatalog,
                          SkillLibraryService skillLibraryService,
                          SkillSearchService skillSearchService,
                          LlmGateway llmGateway,
                          PromptTemplateService promptTemplateService,
                          ContextAssembler contextAssembler,
                          AgentProperties properties,
                          AgentMetrics metrics) {
        this.skillCatalog = skillCatalog;
        this.skillLibraryService = skillLibraryService;
        this.skillSearchService = skillSearchService;
        this.llmGateway = llmGateway;
        this.promptTemplateService = promptTemplateService;
        this.contextAssembler = contextAssembler;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * 能力：选择当前请求使用的 Skill；任何失败都回到原链路或安全兜底。
     *
     * @param state 当前图状态
     * @return Skill 状态增量
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        long start = System.currentTimeMillis();
        Map<String, Object> empty = clearState();
        if (!properties.getSkill().isEnabled()) {
            return empty;
        }
        List<SkillRuntime> candidates = skillLibraryService.installedForRoute();
        if (candidates.isEmpty()) {
            metrics.recordSkillRoute("none", "none", "none", System.currentTimeMillis() - start);
            return empty;
        }
        try {
            String requested = state.requestedSkillCode();
            if (requested != null && !requested.isBlank()) {
                SkillRuntime explicit = candidates.stream()
                        .filter(item -> item.skillCode().equals(requested))
                        .findFirst()
                        .orElse(null);
                if (explicit == null) {
                    return error("指定 Skill 未安装或无权使用");
                }
                log.info("[skill-route] explicit selected={}, version={}",
                        explicit.skillCode(), explicit.version());
                metrics.recordSkillRoute(explicit.skillCode(), explicit.workflowType().name(),
                        "success", System.currentTimeMillis() - start);
                return selectedState(explicit, "用户从技能库手动指定");
            }
            candidates = skillSearchService.rank(
                    state.effectiveQuery(), candidates, properties.getSkill().getMaxCandidates());
            String systemPrompt = promptTemplateService.resolve(
                    "SKILL_ROUTE_SYSTEM", PromptTemplates.SKILL_ROUTE_SYSTEM);
            String userPrompt = buildUserPrompt(state, candidates);
            Allocation allocation = contextAssembler.allocate(ContextScene.INTENT_PLAN, List.of(
                    ContextBlock.single(BlockType.SYSTEM, systemPrompt),
                    ContextBlock.single(BlockType.QUERY, userPrompt)));
            if (allocation.failed()) {
                log.warn("[skill-route] budget failed, continue legacy: {}",
                        allocation.errorMessage());
                metrics.recordSkillRoute("none", "none", "failure", System.currentTimeMillis() - start);
                return empty;
            }
            JsonNode node = llmGateway.generateJson(LlmRequest.of(state.model(),
                    allocation.content(BlockType.SYSTEM),
                    allocation.content(BlockType.QUERY)).scene("skill-route"));
            if (node == null) {
                metrics.recordSkillRoute("none", "none", "failure", System.currentTimeMillis() - start);
                return empty;
            }
            String selectedCode = node.path("skillCode").asText("").trim();
            if (selectedCode.isBlank() || SkillConstants.NONE.equalsIgnoreCase(selectedCode)) {
                metrics.recordSkillRoute("none", "none", "none", System.currentTimeMillis() - start);
                return empty;
            }
            SkillRuntime selected = candidates.stream()
                    .filter(item -> item.skillCode().equals(selectedCode))
                    .findFirst()
                    .orElse(null);
            if (selected == null) {
                log.warn("[skill-route] model returned unknown skill, code={}", selectedCode);
                return empty;
            }
            SkillRuntime verified = skillCatalog.requirePublished(selected.skillCode());
            if (!verified.allowsRole(UserContext.role())
                    || !skillLibraryService.isInstalled(verified)) {
                return error("Skill 无权被当前角色执行");
            }
            String reason = truncate(node.path("reason").asText(""),
                    properties.getSkill().getRouteReasonMaxLength());
            Map<String, Object> updates = selectedState(verified, reason);
            log.info("[skill-route] selected={}, version={}, workflow={}, reason={}",
                    verified.skillCode(), verified.version(), verified.workflowType(), reason);
            metrics.recordSkillRoute(verified.skillCode(), verified.workflowType().name(),
                    "success", System.currentTimeMillis() - start);
            return updates;
        } catch (Exception e) {
            log.warn("[skill-route] failed, continue legacy path: {}", e.getMessage());
            metrics.recordSkillRoute("none", "none", "failure", System.currentTimeMillis() - start);
            return empty;
        }
    }

    /** 构造选中 Skill 的状态增量，自动与手动路径共用同一字段。 */
    private Map<String, Object> selectedState(SkillRuntime verified, String reason) {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.SKILL_CODE, verified.skillCode());
        updates.put(WorkflowState.SKILL_VERSION_ID, verified.versionId());
        updates.put(WorkflowState.SKILL_VERSION, verified.version());
        updates.put(WorkflowState.SKILL_WORKFLOW_TYPE, verified.workflowType().name());
        updates.put(WorkflowState.SKILL_ROUTE_REASON, reason);
        updates.put(WorkflowState.SKILL_MANIFEST_CHECKSUM, verified.checksum());
        updates.put(WorkflowState.ERROR, "");
        return updates;
    }

    /** 候选 Skill 只暴露路由描述和示例，不暴露工具 Schema、Prompt 或内部权限。 */
    private String buildUserPrompt(WorkflowState state, List<SkillRuntime> candidates) {
        int limit = Math.max(1, properties.getSkill().getMaxCandidates());
        StringBuilder builder = new StringBuilder("用户请求：\n")
                .append(state.effectiveQuery()).append("\n\n候选 Skill：\n");
        int count = 0;
        for (SkillRuntime skill : candidates) {
            if (count++ >= limit) {
                break;
            }
            builder.append("- skillCode=").append(skill.skillCode())
                    .append("，name=").append(skill.name())
                    .append("，说明=").append(skill.manifest().routingDescription()).append('\n');
            if (!skill.manifest().examples().isEmpty()) {
                builder.append("  示例=").append(String.join("；", skill.manifest().examples()))
                        .append('\n');
            }
        }
        return builder.toString();
    }

    /** 未选中 Skill 时清空 Skill 字段，防止 checkpoint 恢复复用上一轮能力。 */
    private Map<String, Object> clearState() {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.SKILL_CODE, "");
        updates.put(WorkflowState.SKILL_VERSION_ID, null);
        updates.put(WorkflowState.SKILL_VERSION, null);
        updates.put(WorkflowState.SKILL_WORKFLOW_TYPE, "");
        updates.put(WorkflowState.SKILL_ROUTE_REASON, "");
        updates.put(WorkflowState.SKILL_MANIFEST_CHECKSUM, "");
        return updates;
    }

    /** 构造路由错误，由 Router 进入安全兜底。 */
    private Map<String, Object> error(String message) {
        Map<String, Object> updates = clearState();
        updates.put(WorkflowState.ERROR, message);
        return updates;
    }

    /** 按字符截断模型理由。 */
    private String truncate(String value, int max) {
        String text = value == null ? "" : value.trim();
        return text.length() <= max ? text : text.substring(0, max);
    }
}
