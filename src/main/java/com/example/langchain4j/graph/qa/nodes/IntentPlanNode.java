package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.common.context.Allocation;
import com.example.langchain4j.common.context.BlockType;
import com.example.langchain4j.common.context.ContextAssembler;
import com.example.langchain4j.common.context.ContextBlock;
import com.example.langchain4j.common.context.ContextScene;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.qa.model.QaIntent;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.llm.LlmGateway;
import com.example.langchain4j.llm.model.LlmRequest;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 意图与检索规划节点：一次结构化 LLM 调用同时完成意图分类和知识问答检索计划。
 *
 * 处理流程：
 * 1. 用“原句 + 改写句”双视图作为输入，保留并列结构的同时补全指代；
 * 2. 让模型一次输出意图、主查询、子查询、复杂度和风险；
 * 3. 校验并归一化各字段，子查询数量按配置上限截断；
 * 4. 解析失败或超预算时降级为“知识问答 + 单查询 + 低风险”。
 *
 * 意图、主查询、子查询、复杂度和风险一次产出，减少模型往返；不再用问题长度或关键词
 * 规则判断是否跳过分解，所有查询走同一套语义规划。模型只输出计划，不输出置信度；
 * 检索是否充分由后续证据评估器判断。
 *
 * 防御策略：LLM 失败、解析失败、空计划都降级为“知识问答 + 单查询 + 低风险”，不阻断主链路。
 *
 * 出参：INTENT 意图、INTENT_REASON 判定理由、QUERY_PLAN 检索计划、SUB_QUERIES 子查询。
 */
@Slf4j
@Component
public class IntentPlanNode implements NodeAction<WorkflowState> {

    /** 模型调用入口：负责重试、熔断、限流和 token 统计。 */
    private final LlmGateway llmGateway;
    /** 提示词模板：DB 配置优先，缺失时回退代码默认值。 */
    private final PromptTemplateService promptTemplateService;
    /** 全局配置：子查询上限等。 */
    private final AgentProperties properties;
    /** 上下文预算装配器：规划输入超预算时降级为单查询计划。 */
    private final ContextAssembler contextAssembler;

    /** 注入模型、模板、配置和上下文预算。 */
    public IntentPlanNode(LlmGateway llmGateway, PromptTemplateService promptTemplateService,
                          AgentProperties properties, ContextAssembler contextAssembler) {
        this.llmGateway = llmGateway;
        this.promptTemplateService = promptTemplateService;
        this.properties = properties;
        this.contextAssembler = contextAssembler;
    }

    /**
     * 能力：产出一次检索计划，任何失败都降级而不是抛出。
     *
     * @param state 图状态，读取原始查询与改写后的有效查询
     * @return INTENT、INTENT_REASON、QUERY_PLAN、SUB_QUERIES
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        String effectiveQuery = state.effectiveQuery();
        if (effectiveQuery == null || effectiveQuery.isBlank()) {
            return degradedPlan(state, "空查询");
        }
        long start = System.currentTimeMillis();
        try {
            int maxSubQueries = Math.max(1, properties.getMaxSubQueries());
            String systemPrompt = promptTemplateService.resolveFormatted(
                    "INTENT_PLAN_SYSTEM", PromptTemplates.INTENT_PLAN_SYSTEM, maxSubQueries);
            // 意图规划只有 system 和本轮查询两块，强制块不裁剪，预算只用于拦住异常超长输入
            Allocation allocation = contextAssembler.allocate(ContextScene.INTENT_PLAN, List.of(
                    ContextBlock.single(BlockType.SYSTEM, systemPrompt),
                    ContextBlock.single(BlockType.QUERY, buildUserPrompt(state, effectiveQuery))));
            // 强制块超预算时降级为单查询计划，保持主链路可继续
            if (allocation.failed()) {
                log.warn("[intent-plan] context budget failed: {}", allocation.errorMessage());
                return degradedPlan(state, allocation.errorMessage());
            }
            JsonNode node = llmGateway.generateJson(LlmRequest.of(state.model(),
                    allocation.content(BlockType.SYSTEM),
                    allocation.content(BlockType.QUERY)).scene("intent-plan"));
            if (node == null) {
                return degradedPlan(state, "输出截断或解析失败");
            }
            String intent = QaIntent.normalize(node.path("intent").asText(""));
            String reason = clean(node.path("reason").asText(""));
            String primaryQuery = retrievalQuery(node.path("primaryQuery").asText(""),
                    effectiveQuery);
            List<String> subQueries = readSubQueries(node, primaryQuery, maxSubQueries);
            String complexity = normalizeComplexity(node.path("complexity").asText(""),
                    subQueries.size());
            String risk = normalizeRisk(node.path("risk").asText(""));
            boolean requiresFull = QaIntent.isKnowledge(intent)
                    && ("compound".equals(complexity) || subQueries.size() > 1);
            WorkflowState.QueryPlan plan = new WorkflowState.QueryPlan(
                    primaryQuery, subQueries, complexity, risk, requiresFull, reason);

            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(WorkflowState.INTENT, intent);
            updates.put(WorkflowState.INTENT_REASON, reason);
            updates.put(WorkflowState.QUERY_PLAN, plan);
            updates.put(WorkflowState.SUB_QUERIES, subQueries);
            updates.put(WorkflowState.ERROR, "");
            log.info("[intent-plan] cost={}ms, intent={}, complexity={}, risk={}, primaryLength={}, subQueries={}, reasonLength={}",
                    System.currentTimeMillis() - start, intent, complexity, risk, primaryQuery.length(),
                    subQueries.size(), reason.length());
            return updates;
        } catch (Exception e) {
            log.warn("[intent-plan] cost={}ms, llm/parse failed, degrade to default plan: {}",
                    System.currentTimeMillis() - start, e.getMessage());
            return degradedPlan(state, "模型降级：" + e.getMessage());
        }
    }

    /** 双视图输入：原句保留并列结构，改写句补充指代消解。 */
    private String buildUserPrompt(WorkflowState state, String effectiveQuery) {
        String original = state.query();
        if (original == null || original.isBlank() || original.equals(effectiveQuery)) {
            return effectiveQuery;
        }
        return "用户原句：\n" + original + "\n\n多轮改写句（指代已消解，仅作参照）：\n" + effectiveQuery;
    }

    /** 降级计划：简单对话 + 单查询；不检索、不调工具，避免分类失败时误执行。 */
    private Map<String, Object> degradedPlan(WorkflowState state, String reason) {
        String query = retrievalQuery(state.effectiveQuery(), state.query());
        List<String> subQueries = query.isBlank() ? List.of() : List.of(query);
        WorkflowState.QueryPlan plan = new WorkflowState.QueryPlan(
                query, subQueries, "simple", "low", false, reason);
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.INTENT, QaIntent.DEFAULT);
        updates.put(WorkflowState.INTENT_REASON, reason);
        updates.put(WorkflowState.QUERY_PLAN, plan);
        updates.put(WorkflowState.SUB_QUERIES, subQueries);
        updates.put(WorkflowState.ERROR, "");
        log.warn("[intent-plan] degraded, intent={}, queryLength={}, reason={}",
                QaIntent.DEFAULT, query.length(), reason);
        return updates;
    }

    /** 能力：读取模型给出的子查询列表，过滤空值、去重并按上限截断。 */
    private List<String> readSubQueries(JsonNode node, String primaryQuery, int maxSubQueries) {
        List<String> result = new ArrayList<>();
        JsonNode array = node.path("subQueries");
        if (array.isArray()) {
            for (JsonNode item : array) {
                if (result.size() >= maxSubQueries) {
                    break;
                }
                String query = retrievalQuery(item.asText(""), "");
                if (!query.isBlank() && !result.contains(query)) {
                    result.add(query);
                }
            }
        }
        if (result.isEmpty() && !primaryQuery.isBlank()) {
            result.add(primaryQuery);
        }
        return result;
    }

    /** 能力：主查询兜底：模型给空时退回有效查询。 */
    private String retrievalQuery(String candidate, String fallback) {
        String cleaned = clean(candidate);
        if (cleaned.isBlank()) {
            cleaned = clean(fallback);
        }
        if (cleaned.isBlank()) {
            return "";
        }
        int maxLength = properties.getLimits().getMaxRetrievalQueryLength();
        return cleaned.length() > maxLength ? cleaned.substring(0, maxLength) : cleaned;
    }

    /** 能力：归一化复杂度；未知值按子查询数量推断。 */
    private String normalizeComplexity(String value, int subQueryCount) {
        String normalized = value == null ? "" : value.trim().toLowerCase();
        if ("compound".equals(normalized) || "simple".equals(normalized)) {
            return normalized;
        }
        return subQueryCount > 1 ? "compound" : "simple";
    }

    /** 能力：归一化风险等级，未知值按低风险处理。 */
    private String normalizeRisk(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase();
        return switch (normalized) {
            case "medium", "high", "low" -> normalized;
            default -> "low";
        };
    }

    /** 能力：清洗模型输出，去掉控制字符和首尾空白。 */
    private String clean(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cntrl}]", " ").trim();
    }
}
