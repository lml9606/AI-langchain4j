package com.example.langchain4j.skill;

import com.example.langchain4j.common.context.Allocation;
import com.example.langchain4j.common.context.BlockType;
import com.example.langchain4j.common.context.ContextAssembler;
import com.example.langchain4j.common.context.ContextBlock;
import com.example.langchain4j.common.context.ContextScene;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.llm.LlmGateway;
import com.example.langchain4j.llm.model.LlmRequest;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商户额度诊断参数解析节点。
 *
 * 从用户请求抽取商户编号和月份；用户说“本月/这个月/当月”时由代码补当前上海时区月份。
 * 缺参时生成追问，不进入跨商户查询。
 */
@Slf4j
@Component
public class MerchantDiagnosisResolveNode implements NodeAction<WorkflowState> {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final LlmGateway llmGateway;
    private final PromptTemplateService promptTemplateService;
    private final ContextAssembler contextAssembler;

    /** 注入模型、提示词与上下文预算。 */
    public MerchantDiagnosisResolveNode(LlmGateway llmGateway,
                                        PromptTemplateService promptTemplateService,
                                        ContextAssembler contextAssembler) {
        this.llmGateway = llmGateway;
        this.promptTemplateService = promptTemplateService;
        this.contextAssembler = contextAssembler;
    }

    /**
     * 能力：解析商户和月份；成功时写入 TASK_ARGS，缺参时写入追问文案。
     *
     * @param state 当前图状态
     * @return 参数、缺参标记、追问结果或错误
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        String query = state.effectiveQuery();
        try {
            String system = promptTemplateService.resolve(
                    "MERCHANT_DIAGNOSIS_RESOLVE_SYSTEM",
                    PromptTemplates.MERCHANT_DIAGNOSIS_RESOLVE_SYSTEM);
            Allocation allocation = contextAssembler.allocate(ContextScene.TASK_RESOLVE, List.of(
                    ContextBlock.single(BlockType.SYSTEM, system),
                    ContextBlock.single(BlockType.QUERY, "用户请求：\n" + query)));
            if (allocation.failed()) {
                return error(allocation.errorMessage());
            }
            JsonNode node = llmGateway.generateJson(LlmRequest.of(state.model(),
                    allocation.content(BlockType.SYSTEM),
                    allocation.content(BlockType.QUERY)).scene("merchant-diagnosis-resolve"));
            if (node == null) {
                return error("无法解析商户诊断参数");
            }
            String merchantNo = node.path("merchantNo").asText("").trim();
            String month = node.path("month").asText("").trim();
            if (month.isBlank() && containsCurrentMonth(query)) {
                month = YearMonth.now(BUSINESS_ZONE).toString();
            }
            List<String> missing = new ArrayList<>();
            if (merchantNo.isBlank()) {
                missing.add("商户编号或商户名称");
            }
            if (month.isBlank()) {
                missing.add("查询月份");
            } else if (!month.matches("\\d{4}-(0[1-9]|1[0-2])")) {
                missing.add("合法的查询月份（YYYY-MM）");
            }
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("merchantNo", merchantNo);
            args.put("month", month);
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(WorkflowState.TASK_ARGS, args);
            updates.put(WorkflowState.TASK_MISSING, missing);
            updates.put(WorkflowState.TASK_PENDING_ACTION, Map.of());
            updates.put(WorkflowState.TASK_CONFIRMATION_REQUIRED, false);
            if (!missing.isEmpty()) {
                updates.put(WorkflowState.TASK_CLARIFY, true);
                updates.put(WorkflowState.TASK_CONFIDENCE, 1.0);
                updates.put(WorkflowState.TASK_CONFIDENCE_REASON, "缺少商户诊断必要参数");
                updates.put(WorkflowState.RESULT,
                        "为了查询商户额度使用情况，还需要您补充：" + String.join("、", missing) + "。");
                updates.put(WorkflowState.ERROR, "");
                log.info("[merchant-diagnosis-resolve] clarification, missing={}", missing);
            } else {
                updates.put(WorkflowState.TASK_CLARIFY, false);
                updates.put(WorkflowState.ERROR, "");
                log.info("[merchant-diagnosis-resolve] done, merchantNo={}, month={}",
                        merchantNo, month);
            }
            return updates;
        } catch (Exception e) {
            log.warn("[merchant-diagnosis-resolve] failed: {}", e.getMessage());
            return error("商户诊断参数解析失败，请稍后重试");
        }
    }

    /** 识别当前月表达，用于代码补齐月份，不依赖模型自行计算当前日期。 */
    private boolean containsCurrentMonth(String query) {
        return query != null && (query.contains("本月")
                || query.contains("这个月")
                || query.contains("当月")
                || query.contains("这月"));
    }

    /** 构造图级错误。 */
    private Map<String, Object> error(String message) {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.ERROR, message);
        return updates;
    }
}
