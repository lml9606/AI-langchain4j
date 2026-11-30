package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.common.constant.ChatOptions;
import com.example.langchain4j.common.context.Allocation;
import com.example.langchain4j.common.context.BlockType;
import com.example.langchain4j.common.context.ContextAssembler;
import com.example.langchain4j.common.context.ContextBlock;
import com.example.langchain4j.common.context.ContextScene;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.qa.model.QaIntent;
import com.example.langchain4j.graph.qa.support.EvidenceAssessor;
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
import java.util.Locale;
import java.util.Map;

/**
 * 分层质量校验节点：先跑便宜的规则，再决定要不要花一次 LLM 调用。
 *
 * 校验流程（成本从低到高）：
 * 1. 规则层：空回答、过短、格式错误 → 直接判失败；
 * 2. 非知识问答（闲聊/代码生成）→ 直接通过，不查证据；
 * 3. 证据层：知识问答必须带检索资料，并计算回答对资料的词面支撑度；
 * 4. LLM 层：只在高风险、低证据、deep、重试轮、上下文不完整或支撑不足时调用。
 *
 * 这样既保留防幻觉能力，又避免每个简单问题都多付一次 3~4 秒的 LLM 质检。
 *
 * 由 AgentGraphBuilder 挂在 validate 节点，出参写 VALIDATION（结果+问题码+原因）、
 * RETRY_COUNT（失败时 +1）和 FINAL_CONFIDENCE（最终置信度）。
 */
@Slf4j
@Component
public class ValidateNode implements NodeAction<WorkflowState> {

    /** 问题码：输出格式问题，路由据此决定重试生成还是转兜底。 */
    public static final String ISSUE_FORMAT = "format";
    /** 问题码：回答与检索资料不匹配，路由据此触发纠错重查。 */
    public static final String ISSUE_GROUNDING = "grounding";

    /** 模型调用入口，仅在需要 LLM 质检时使用。 */
    private final LlmGateway llmGateway;
    /** 提示词模板：DB 配置优先，缺失时回退代码默认值。 */
    private final PromptTemplateService promptTemplateService;
    /** 证据评估器：计算回答对资料的词面支撑度。 */
    private final EvidenceAssessor evidenceAssessor;
    /** 全局配置：重试上限、最短回答长度、校验原因截断长度等。 */
    private final AgentProperties properties;
    /** 上下文预算装配器：质检输入超预算时走 fail-open。 */
    private final ContextAssembler contextAssembler;

    /** 注入质检所需的模型、模板、证据评估、配置和上下文预算。 */
    public ValidateNode(LlmGateway llmGateway, PromptTemplateService promptTemplateService,
                        EvidenceAssessor evidenceAssessor, AgentProperties properties,
                        ContextAssembler contextAssembler) {
        this.llmGateway = llmGateway;
        this.promptTemplateService = promptTemplateService;
        this.evidenceAssessor = evidenceAssessor;
        this.properties = properties;
        this.contextAssembler = contextAssembler;
    }
    /**
     * 能力：对生成结果做分层校验，返回状态增量；不修改回答本身。
     *
     * 先规则、再证据、最后按需 LLM，任何一层判失败都会增加重试计数并记录问题码。
     *
     * @param state 图状态，读取回答、意图、检索资料、风险等级和重试次数
     * @return VALIDATION 校验结果、RETRY_COUNT 重试计数、FINAL_CONFIDENCE 最终置信度
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        if (!isValid(state.result(), state.intent())) {
            return fail(state, ISSUE_FORMAT, "输出为空、过于简短或格式错误");
        }
        if (!QaIntent.isKnowledge(state.intent())) {
            return pass(state, 1.0);
        }
        if (state.context().isBlank()) {
            return fail(state, ISSUE_GROUNDING, "知识问答缺少检索证据");
        }

        double support = evidenceAssessor.answerSupport(state.result(), state.context());
        if (!shouldLlmCheck(state, support)) {
            log.info("[validate] passed by rules, retryCount={}, support={}, confidence={}",
                    state.retryCount(), String.format(Locale.ROOT, "%.2f", support),
                    state.retrievalEvidence().confidence());
            return pass(state, Math.min(1.0, 0.75 + 0.25 * support));
        }

        QaResult qa = llmCheck(state);
        if (!qa.valid()) {
            return fail(state, qa.issue(), qa.reason());
        }
        log.info("[validate] passed by llm, retryCount={}, support={}",
                state.retryCount(), String.format(Locale.ROOT, "%.2f", support));
        return pass(state, 0.9);
    }

    /** 质检升级条件：只在高风险/低证据/深链路/重试或支撑不足时调用 LLM。 */
    private boolean shouldLlmCheck(WorkflowState state, double support) {
        return ChatOptions.ANSWER_MODE_DEEP.equals(state.answerMode())
                || state.retryCount() > 0
                || "high".equalsIgnoreCase(state.queryPlan().risk())
                || !state.retrievalEvidence().sufficient()
                || state.contextIncomplete()
                || support < properties.getRetrieval().getMinAnswerSupport();
    }

    /** 通过：写入质检结果、证据支撑置信度与最终置信度（取检索/支撑两者较小值）。 */
    private Map<String, Object> pass(WorkflowState state, double groundingConfidence) {
        double grounding = Math.max(0.0, Math.min(1.0, groundingConfidence));
        double retrieval = state.retrievalEvidence().confidence();
        double finalConfidence = retrieval <= 0.0 ? grounding : Math.min(retrieval, grounding);
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.VALIDATION, WorkflowState.Validation.of(true, "", ""));
        updates.put(WorkflowState.GROUNDING_CONFIDENCE, grounding);
        updates.put(WorkflowState.FINAL_CONFIDENCE, finalConfidence);
        return updates;
    }

    /**
     * 能力：记录一次校验失败，并把重试计数加一。
     *
     * @param issue  问题码，决定路由走向（format 重试生成，grounding 触发纠错重查）
     * @param reason 失败原因，按配置长度截断后写入状态
     */
    private Map<String, Object> fail(WorkflowState state, String issue, String reason) {
        int retries = state.retryCount() + 1;
        log.warn("[validate] failed, intent={}, issue={}, retryCount={}, resultLength={}",
                state.intent(), issue, retries, state.result() == null ? 0 : state.result().length());
        return Map.of(
                WorkflowState.RETRY_COUNT, retries,
                WorkflowState.VALIDATION, WorkflowState.Validation.of(false, issue, truncate(reason)));
    }

    /**
     * 能力：调用模型做语义质检，判断候选回答是否被参考资料支撑。
     *
     * 上下文超预算时 fail-open（返回通过），宁可漏检也不阻塞用户拿到回答；
     * 模型输出无法解析时同样视为通过，避免把格式问题升级成整轮失败。
     */
    private QaResult llmCheck(WorkflowState state) {
        // 问题和候选回答必须完整参与判断，参考资料超出预算时按段落边界截断
        Allocation allocation = contextAssembler.allocate(ContextScene.VALIDATE, List.of(
                ContextBlock.single(BlockType.QUERY, "用户需求：\n" + nullSafe(state.effectiveQuery())),
                ContextBlock.single(BlockType.RETRIEVAL, "参考资料：\n" + nullSafe(state.context())),
                ContextBlock.single(BlockType.ANSWER, "候选回答：\n" + nullSafe(state.result()))));
        // 强制块超预算时无法质检，按 fail-open 处理，避免用户因质检输入过长而收不到回答
        if (allocation.failed()) {
            log.warn("[validate] context budget failed, skip llm check: {}", allocation.errorMessage());
            return QaResult.pass();
        }
        String userPrompt = allocation.content(BlockType.QUERY)
                + "\n\n" + allocation.content(BlockType.RETRIEVAL)
                + "\n\n" + allocation.content(BlockType.ANSWER);
        try {
            JsonNode node = llmGateway.generateJson(LlmRequest.of(state.model(),
                    promptTemplateService.resolve("VALIDATE_LLM_SYSTEM", PromptTemplates.VALIDATE_LLM_SYSTEM),
                    userPrompt).scene("validate"));
            if (node == null) {
                return QaResult.pass();
            }
            boolean valid = node.hasNonNull("valid") ? node.get("valid").asBoolean(false) : true;
            if (valid) {
                return QaResult.pass();
            }
            String issue = ISSUE_GROUNDING.equals(node.path("issue").asText(""))
                    ? ISSUE_GROUNDING : ISSUE_FORMAT;
            String reason = node.path("reason").asText("");
            log.warn("[validate] llm check failed, issue={}, reasonLength={}",
                    issue, reason == null ? 0 : reason.length());
            return new QaResult(false, issue, reason);
        } catch (Exception e) {
            log.warn("[validate] llm check degraded, pass: {}", e.getMessage());
            return QaResult.pass();
        }
    }

    /** 能力：按配置上限截断失败原因，避免超长文本落进状态和日志。 */
    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        int maxLength = properties.getLimits().getMaxValidationReasonLength();
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    /** 能力：判断回答是否满足最低格式要求（非空、非过短）。 */
    private boolean isValid(String result, String intent) {
        if (result == null || result.isBlank()) {
            return false;
        }
        String trimmed = result.trim();
        if (!QaIntent.CHITCHAT.equals(intent)
                && trimmed.length() < properties.getLimits().getMinResultLength()) {
            return false;
        }
        // 不做“致歉短语”黑名单：正常回答也可能礼貌表达不确定。
        // 真正的模型失败由生成节点抛错并走 fallback，不能靠关键词猜测。
        return true;
    }

    /** 空值转空串，避免模板拼接出现字面 null。 */
    private String nullSafe(String text) {
        return text == null ? "" : text;
    }

    /** LLM 质检结果：valid 表示是否通过，issue/reason 仅在失败时有意义。 */
    private record QaResult(boolean valid, String issue, String reason) {
        static QaResult pass() {
            return new QaResult(true, "", "");
        }
    }
}
