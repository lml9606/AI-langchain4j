package com.example.langchain4j.graph.task.nodes;

import com.example.langchain4j.common.context.Allocation;
import com.example.langchain4j.common.context.BlockType;
import com.example.langchain4j.common.context.ContextAssembler;
import com.example.langchain4j.common.context.ContextBlock;
import com.example.langchain4j.common.context.ContextScene;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.util.Texts;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.guard.OutputGuardService;
import com.example.langchain4j.llm.LlmGateway;
import com.example.langchain4j.llm.model.LlmRequest;
import com.example.langchain4j.llm.model.LlmResult;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务回答节点：把工具轨迹与证据合成最终答复，并给出可解释置信度。
 *
 * 证据清单由系统统一追加（不依赖模型自觉引用），保证每条回答都有可追溯来源；
 * 置信度采用确定性启发式，便于离线复现与验证，不引入额外 LLM 判分成本。
 *
 * 处理流程：
 * 1. 汇总工具证据与执行轨迹；
 * 2. 优先让模型基于证据组织回答；模型不可用或上下文超预算时走确定性摘要；
 * 3. 过输出敏感词审核；
 * 4. 计算置信度并统一追加参考依据。
 *
 * 出参：RESULT 回答、TASK_CONFIDENCE 置信度、TASK_CONFIDENCE_REASON 置信度理由、
 * TOKEN_USAGE 用量。
 */
@Slf4j
@Component
public class TaskAnswerNode implements NodeAction<WorkflowState> {

    /** 模型调用入口：负责重试、熔断、限流和 token 统计。 */
    private final LlmGateway llmGateway;
    /** 输出侧敏感词门禁：命中后整段替换为拒答文案。 */
    private final OutputGuardService outputGuardService;
    /** 提示词模板：DB 配置优先，缺失时回退代码默认值。 */
    private final PromptTemplateService promptTemplateService;
    /** 全局配置：证据条数、片段长度、轨迹条数等展示上限。 */
    private final AgentProperties properties;
    /** 上下文预算装配器：证据输入超预算时走确定性回答。 */
    private final ContextAssembler contextAssembler;

    /** 注入 LLM、输出安全审核、提示词服务与上下文预算装配器。 */
    public TaskAnswerNode(LlmGateway llmGateway,
                          OutputGuardService outputGuardService,
                          PromptTemplateService promptTemplateService,
                          AgentProperties properties,
                          ContextAssembler contextAssembler) {
        this.llmGateway = llmGateway;
        this.outputGuardService = outputGuardService;
        this.promptTemplateService = promptTemplateService;
        this.properties = properties;
        this.contextAssembler = contextAssembler;
    }

    /**
     * 能力：把工具轨迹与证据合成最终答复，并给出可解释的置信度。
     *
     * 不抛异常：模型失败、超预算、输出被拦截都降级为确定性结果。
     *
     * @param state 图状态，读取任务证据、执行轨迹和 ReAct 停止原因
     * @return RESULT、TASK_CONFIDENCE、TASK_CONFIDENCE_REASON、TOKEN_USAGE
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        List<Map<String, Object>> evidence = state.taskEvidence();
        List<Map<String, Object>> trace = state.taskTrace();
        String stopReason = state.reactStopReason();
        String answer;
        Integer tokenUsage = null;
        String systemPrompt = promptTemplateService.resolve(
                "TASK_ANSWER_SYSTEM", PromptTemplates.TASK_ANSWER_SYSTEM);
        String userPrompt = buildUserPrompt(state, evidence, trace, stopReason);
        LlmResult result = userPrompt == null ? null : generateAnswer(state, systemPrompt, userPrompt);
        if (result == null) {
            // 步骤2：上下文超预算或模型不可用时降级为确定性摘要，保证任务轮仍有可读结果
            answer = deterministicAnswer(trace, evidence, stopReason);
        } else {
            answer = result.text();
            tokenUsage = result.tokenUsage();
        }
        // 步骤3：输出侧安全审核（与主生成同一套敏感词门禁）
        if (outputGuardService.blocked(answer)) {
            answer = OutputGuardService.BLOCKED_ANSWER;
        } else {
            // 步骤4：系统统一追加参考依据，保证引用覆盖率可统计；被安全拦截时不追加，避免泄露来源
            answer = appendCitations(answer, evidence);
        }
        // 步骤5：确定性置信度评分
        long successCalls = trace.stream().filter(item -> Boolean.TRUE.equals(item.get("success"))).count();
        int failures = trace.size() - (int) successCalls;
        double confidence = confidence(evidence.size(), (int) successCalls, failures);
        String reason = confidenceReason(evidence.size(), (int) successCalls, failures);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.RESULT, answer);
        updates.put(WorkflowState.TASK_CONFIDENCE, confidence);
        updates.put(WorkflowState.TASK_CONFIDENCE_REASON, reason);
        if (tokenUsage != null) {
            updates.put(WorkflowState.TOKEN_USAGE, tokenUsage);
        }
        log.info("[task-answer] evidence={}, calls={}, confidence={}, stopReason={}, resultLength={}, tokenUsage={}",
                evidence.size(), trace.size(), confidence, stopReason,
                answer == null ? 0 : answer.length(), tokenUsage);
        return updates;
    }

    /** 拼装用户问题、工具轨迹和证据清单，供回答模型参考。 */
    private String buildUserPrompt(WorkflowState state,
                                   List<Map<String, Object>> evidence,
                                   List<Map<String, Object>> trace,
                                   String stopReason) {
        StringBuilder builder = new StringBuilder();
        builder.append("用户问题：\n").append(state.effectiveQuery()).append("\n\n");
        // 长期记忆只作参考：业务数据必须以工具结果为准，避免旧偏好覆盖当前事实
        String memory = state.memory();
        if (memory != null && !memory.isBlank()) {
            builder.append("用户长期记忆（仅供参考，与工具结果冲突时以工具结果为准）：\n")
                    .append(memory).append("\n\n");
        }
        builder.append("工具执行轨迹：\n");
        if (trace.isEmpty()) {
            builder.append("（无）\n");
        } else {
            int index = 1;
            for (Map<String, Object> item : trace) {
                builder.append(index++);
                Object stepNo = item.get("stepNo");
                if (stepNo != null && !"0".equals(String.valueOf(stepNo))) {
                    builder.append(" [步骤").append(stepNo).append("]");
                }
                builder.append(". 工具=").append(item.get("tool"))
                        .append("，成功=").append(item.get("success"))
                        .append("，结果=").append(item.get("summary"));
                Object errorCode = item.get("errorCode");
                if (errorCode != null && !String.valueOf(errorCode).isBlank()) {
                    builder.append("，错误码=").append(errorCode);
                }
                builder.append('\n');
            }
        }
        builder.append("\n工具证据：\n");
        if (evidence.isEmpty()) {
            builder.append("（无）\n");
        } else {
            int index = 1;
            for (Map<String, Object> item : evidence) {
                if (index > maxEvidence()) {
                    break;
                }
                builder.append('[').append(index++).append("] ")
                        .append(item.get("title")).append("：")
                        .append(Texts.truncate(String.valueOf(item.get("snippet")), maxSnippet()))
                        .append('\n');
            }
        }
        if (stopReason != null && !stopReason.isBlank()) {
            builder.append("\n诊断停止原因：").append(stopReason).append('\n');
        }
        builder.append("\n请只基于以上证据回答，不要编造。");
        // 证据、轨迹和记忆都依赖工具结果，整体作为一个强制输入块统一过预算：
        // 任务回答不允许丢证据，超限时直接失败提示用户缩小查询范围，而不是悄悄少答
        Allocation allocation = contextAssembler.allocate(ContextScene.TASK_ANSWER,
                List.of(ContextBlock.single(BlockType.QUERY, builder.toString())));
        if (allocation.failed()) {
            log.warn("[task-answer] context budget failed: {}", allocation.errorMessage());
            return null;
        }
        return allocation.content(BlockType.QUERY);
    }

    /**
     * 调用模型生成任务回答。
     *
     * 任何 LLM 异常都返回 null，由调用方统一降级为确定性摘要，避免两条降级路径分叉。
     */
    private LlmResult generateAnswer(WorkflowState state, String systemPrompt, String userPrompt) {
        try {
            return llmGateway.generate(LlmRequest.of(state.model(), systemPrompt, userPrompt)
                    .scene("task-answer"));
        } catch (BizException e) {
            log.warn("[task-answer] llm failed, use deterministic summary: {}", e.getMessage());
            return null;
        } catch (Exception e) {
            log.error("[task-answer] unexpected error, use deterministic summary", e);
            return null;
        }
    }

    /** 模型不可用时的确定性答复：直接汇总工具结果，不编造 */
    private String deterministicAnswer(List<Map<String, Object>> trace,
                                       List<Map<String, Object>> evidence,
                                       String stopReason) {
        if (!evidence.isEmpty()) {
            return "已查询到相关业务数据，关键结果如下：\n\n"
                    + Texts.truncate(String.valueOf(evidence.get(0).get("snippet")), maxSnippet());
        }
        if (!trace.isEmpty()) {
            return "本次查询未返回有效数据。\n\n"
                    + Texts.truncate(String.valueOf(trace.get(0).get("summary")), maxSnippet());
        }
        if (stopReason != null && !stopReason.isBlank()) {
            return "本轮未能执行查询：" + stopReason + "。请补充更明确的查询条件后重试。";
        }
        return "未查询到相关业务数据，请确认查询条件或稍后重试。";
    }

    /** 统一追加参考依据；evidence 已按来源去重前的顺序截断 */
    private String appendCitations(String answer, List<Map<String, Object>> evidence) {
        if (evidence.isEmpty() || answer == null || answer.isBlank()) {
            return answer;
        }
        if (answer.contains("**参考依据**")) {
            return answer;
        }
        StringBuilder builder = new StringBuilder(answer.trim());
        builder.append("\n\n**参考依据**\n");
        int index = 1;
        for (Map<String, Object> item : evidence) {
            if (index > maxEvidence()) {
                break;
            }
            builder.append(index++).append(". ")
                    .append(item.get("title"))
                    .append("（来源：").append(item.get("sourceId")).append("）\n");
        }
        return builder.toString().trim();
    }

    /** 按证据数量与工具失败次数计算确定性置信度。 */
    private double confidence(int evidenceCount, int successCalls, int failures) {
        if (evidenceCount == 0) {
            return successCalls > 0 ? 0.35 : 0.2;
        }
        double score = 0.5 + 0.1 * Math.min(3, evidenceCount);
        if (failures == 0) {
            score += 0.15;
        } else {
            score -= 0.1 * failures;
        }
        return Math.max(0.3, Math.min(0.95, Math.round(score * 100.0) / 100.0));
    }

    /** 生成可解释的置信度说明。 */
    private String confidenceReason(int evidenceCount, int successCalls, int failures) {
        if (evidenceCount == 0) {
            return "未获得工具证据（成功调用 " + successCalls + " 次，失败 " + failures + " 次）";
        }
        return "基于 " + evidenceCount + " 条工具证据，工具调用成功 " + successCalls + " 次、失败 " + failures + " 次";
    }

    private int maxEvidence() {
        return properties.getLimits().getTaskAnswerMaxEvidence();
    }

    private int maxSnippet() {
        return properties.getLimits().getTaskAnswerMaxSnippet();
    }

}
