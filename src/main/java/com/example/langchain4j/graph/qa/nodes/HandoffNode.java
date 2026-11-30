package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 转人工节点：知识库检索无结果时的出口。
 *
 * 处理流程：
 * 1. 记录触发转人工的意图、查询长度和根因，便于排查检索质量；
 * 2. 返回固定转人工提示，不进入 LLM 生成，避免模型在无资料时编造；
 * 3. 写入 HANDOFF 标记，服务层据此自动创建工单。
 *
 * 出参：RESULT 转人工文案、HANDOFF=true。
 */
@Slf4j
@Component
public class HandoffNode implements NodeAction<WorkflowState> {

    /** 提示词模板：DB 配置优先，缺失时回退代码默认值。 */
    private final PromptTemplateService promptTemplateService;

    /** 注入提示词服务。 */
    public HandoffNode(PromptTemplateService promptTemplateService) {
        this.promptTemplateService = promptTemplateService;
    }

    /**
     * 能力：在无可用资料时把会话交给人工，并留下可追踪的标记。
     *
     * @param state 图状态，读取意图、查询、上下文和根因用于日志
     * @return RESULT 转人工文案、HANDOFF=true
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        // 步骤1：记录触发转人工的意图与查询，便于排查检索质量
        log.warn("[handoff] no knowledge match, intent={}, queryLength={}, contextLength={}, rootCause={}",
                state.intent(), state.effectiveQuery().length(), state.context().length(), state.rootCause());
        // 步骤2：返回增量更新：固定转人工提示 + 转人工标记（服务层据此建工单）
        // 提示词走配置化解析：DB 有覆盖用 DB 版，否则兜底代码默认值
        return Map.of(
                WorkflowState.RESULT,
                promptTemplateService.resolve("HANDOFF_ANSWER", PromptTemplates.HANDOFF_ANSWER),
                WorkflowState.HANDOFF, true);
    }
}
