package com.example.langchain4j.skill;

import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.business.merchant.MerchantQuotaDiagnosisResult;
import com.example.langchain4j.business.merchant.MerchantQuotaDiagnosisService;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.metrics.AgentMetrics;
import com.example.langchain4j.common.util.Texts;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.tool.api.model.ToolEvidence;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商户额度诊断执行节点。
 *
 * 执行前重新加载本轮固定的 Skill 版本并校验工具白名单；查询阶段只调用只读诊断服务，
 * 不经过模型自由工具循环。成功、权限拒绝和业务失败都会形成可回答的轨迹。
 */
@Slf4j
@Component
public class MerchantDiagnosisNode implements NodeAction<WorkflowState> {

    private final SkillCatalog skillCatalog;
    private final SkillLibraryService skillLibraryService;
    private final MerchantQuotaDiagnosisService diagnosisService;
    private final AgentProperties properties;
    private final AgentMetrics metrics;

    /** 注入 Skill 目录、诊断服务和展示上限配置。 */
    public MerchantDiagnosisNode(SkillCatalog skillCatalog,
                                 SkillLibraryService skillLibraryService,
                                 MerchantQuotaDiagnosisService diagnosisService,
                                 AgentProperties properties,
                                 AgentMetrics metrics) {
        this.skillCatalog = skillCatalog;
        this.skillLibraryService = skillLibraryService;
        this.diagnosisService = diagnosisService;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * 能力：执行固定只读跨商户诊断，并把结果转换为任务回答可消费的轨迹、证据和业务行。
     *
     * @param state 当前状态，要求包含 skillCode、skillVersionId 和任务参数
     * @return 轨迹、证据、业务数据或错误
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        if (state.userId() == null || state.userId().isBlank()) {
            return error("缺少用户身份，拒绝跨商户查询");
        }
        if (state.skillCode().isBlank() || state.skillVersionId() == null) {
            return error("商户诊断缺少固定 Skill 版本，拒绝执行");
        }
        if (!SkillWorkflowType.MERCHANT_QUOTA_DIAGNOSIS.name().equals(state.skillWorkflowType())) {
            return error("当前 Skill 工作流与商户诊断节点不匹配");
        }

        String merchantNo = text(state.taskArgs(), "merchantNo");
        String month = text(state.taskArgs(), "month");
        if (merchantNo.isBlank() || month.isBlank()) {
            return error("商户编号或月份缺失，拒绝跨商户查询");
        }
        long start = System.currentTimeMillis();
        try {
            SkillRuntime runtime = skillCatalog.requireVersion(
                    state.skillCode(), state.skillVersionId());
            if (!runtime.allowsRole(UserContext.role())
                    || !skillLibraryService.isInstalled(runtime)
                    || !runtime.allowsTool(SkillConstants.TOOL_DIAGNOSE_MERCHANT_QUOTA_USAGE)) {
                return failedTrace(merchantNo, month, start,
                        "当前 Skill 不允许该角色或工具执行商户诊断", "SKILL_FORBIDDEN");
            }
            MerchantQuotaDiagnosisResult result = diagnosisService.diagnose(
                    state.userId(), UserContext.role(), state.conversationId(),
                    state.conversationId(), runtime.skillCode(), runtime.version(),
                    merchantNo, month);
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(WorkflowState.TASK_TRACE, List.of(trace(
                    merchantNo, month, true, result.summary(), "", result.costMs())));
            updates.put(WorkflowState.TASK_EVIDENCE, evidence(result.evidence()));
            updates.put(WorkflowState.TASK_DATA, result.businessData());
            updates.put(WorkflowState.TASK_SOURCE_TYPE, "MERCHANT");
            updates.put(WorkflowState.TASK_SOURCE_ID, merchantNo);
            updates.put(WorkflowState.TASK_CLARIFY, false);
            updates.put(WorkflowState.TASK_CONFIRMATION_REQUIRED, false);
            updates.put(WorkflowState.TASK_PENDING_ACTION, Map.of());
            updates.put(WorkflowState.ERROR, "");
            log.info("[merchant-diagnosis-node] done, operator={}, merchant={}, month={}, "
                            + "outcome={}, rows={}, evidence={}, costMs={}",
                    state.userId(), merchantNo, month, result.outcomeCode(),
                    result.businessData().size(), result.evidence().size(),
                    System.currentTimeMillis() - start);
            metrics.recordSkillExecution(state.skillCode(), true,
                    System.currentTimeMillis() - start);
            return updates;
        } catch (BizException e) {
            log.warn("[merchant-diagnosis-node] rejected/failed, operator={}, merchant={}, "
                            + "message={}", state.userId(), merchantNo, e.getMessage());
            Map<String, Object> updates = failedTrace(merchantNo, month, start, e.getMessage(),
                    String.valueOf(e.getCode()));
            metrics.recordSkillExecution(state.skillCode(), false,
                    System.currentTimeMillis() - start);
            return updates;
        } catch (Exception e) {
            log.error("[merchant-diagnosis-node] unexpected failure, operator={}, merchant={}",
                    state.userId(), merchantNo, e);
            metrics.recordSkillExecution(state.skillCode(), false,
                    System.currentTimeMillis() - start);
            return error("商户额度诊断失败，请稍后重试");
        }
    }

    /** 失败也保留轨迹，让回答节点明确说明拒绝或查询失败原因。 */
    private Map<String, Object> failedTrace(String merchantNo, String month, long start,
                                            String message, String errorCode) {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.TASK_TRACE, List.of(trace(
                merchantNo, month, false, message, errorCode,
                System.currentTimeMillis() - start)));
        updates.put(WorkflowState.TASK_EVIDENCE, List.of());
        updates.put(WorkflowState.TASK_DATA, List.of());
        updates.put(WorkflowState.TASK_CLARIFY, false);
        updates.put(WorkflowState.ERROR, "");
        return updates;
    }

    /** 构造单条诊断轨迹。 */
    private Map<String, Object> trace(String merchantNo, String month, boolean success,
                                      String summary, String errorCode, long costMs) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("tool", SkillConstants.TOOL_DIAGNOSE_MERCHANT_QUOTA_USAGE);
        item.put("args", Map.of("merchantNo", merchantNo, "month", month));
        item.put("purpose", "查询商户报名、额度和交易使用情况");
        item.put("success", success);
        item.put("summary", Texts.truncate(summary,
                properties.getLimits().getTaskSummaryMaxLength()));
        item.put("errorCode", errorCode == null ? "" : errorCode);
        item.put("costMs", costMs);
        item.put("stepNo", 0);
        return item;
    }

    /** 把 ToolEvidence 转换成任务回答节点使用的引用结构。 */
    private List<Map<String, Object>> evidence(List<ToolEvidence> source) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ToolEvidence item : source) {
            if (result.size() >= properties.getLimits().getTaskEvidenceMaxEntries()) {
                break;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", item.type());
            row.put("sourceId", item.sourceId());
            row.put("title", item.title());
            row.put("snippet", Texts.truncate(item.snippet(),
                    properties.getLimits().getTaskSummaryMaxLength()));
            row.put("score", item.score());
            result.add(row);
        }
        return result;
    }

    /** 读取非空参数文本。 */
    private String text(Map<String, Object> args, String key) {
        Object value = args.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** 构造图级失败。 */
    private Map<String, Object> error(String message) {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.ERROR, message);
        return updates;
    }
}
