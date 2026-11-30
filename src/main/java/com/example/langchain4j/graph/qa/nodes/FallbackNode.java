package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 兜底节点：所有异常路径的最终出口，输出固定降级答案，保证图永远有输出。
 *
 * 处理流程：
 * 1. 记录进入兜底的原因（错误信息 + 当前意图），便于排查；
 * 2. 返回固定降级答案，并保留原始错误信息；
 * 3. 写入 FALLBACK 标记，服务层据此区分正常回答和降级回答。
 *
 * 出参：RESULT 降级文案、FALLBACK=true、ERROR 原始错误。
 */
@Slf4j
@Component
public class FallbackNode implements NodeAction<WorkflowState> {

    /** 提示词模板：DB 配置优先，缺失时回退代码默认值。 */
    private final PromptTemplateService promptTemplateService;

    /** 注入提示词服务。 */
    public FallbackNode(PromptTemplateService promptTemplateService) {
        this.promptTemplateService = promptTemplateService;
    }

    /**
     * 能力：在不做任何外部调用的前提下返回可读的降级答案。
     *
     * @param state 图状态，读取 error 和 intent 用于日志
     * @return RESULT、FALLBACK、ERROR
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        // 步骤1：记录进入兜底的原因（错误信息 + 当前意图），便于问题排查
        log.warn("[fallback] entering fallback, error={}, intent={}",
                state.error(), state.intent());
        // 步骤2：返回增量更新：固定降级答案 + 兜底标记 + 保留原始错误信息
        // 提示词走配置化解析：DB 有覆盖用 DB 版，否则兜底代码默认值
        return Map.of(
                WorkflowState.RESULT,
                promptTemplateService.resolve("FALLBACK_ANSWER", PromptTemplates.FALLBACK_ANSWER),
                WorkflowState.FALLBACK, true,
                WorkflowState.ERROR, state.error());
    }
}
