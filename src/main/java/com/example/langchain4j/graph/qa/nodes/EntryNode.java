package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.state.WorkflowState;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 守卫节点：图入口的防御性校验，保证进入后续节点前输入是干净且有界的。
 *
 * 处理流程：
 * 1. 空输入直接标记错误（走兜底），不进入 LLM；
 * 2. 剔除控制字符并去首尾空白，做基础 prompt 注入防护；
 * 3. 超过长度上限直接截断，保护下游 token 开销；
 * 4. 种入默认子查询并归零跨轮计数；IntentPlanNode 会在知识问答意图下覆盖为规划结果。
 *
 * 出参：QUERY 清洗后的输入、SUB_QUERIES 默认子查询、ERROR 空串；
 * 空输入时 ERROR 非空，并带上 perTurnReset 的跨轮计数归零。
 */
@Slf4j
@Component
public class EntryNode implements NodeAction<WorkflowState> {

    /** 全局配置：输入长度上限等。 */
    private final AgentProperties properties;

    /** 注入全局配置。 */
    public EntryNode(AgentProperties properties) {
        this.properties = properties;
    }

    /**
     * 能力：清洗并校验本轮输入，返回图后续节点使用的初始状态增量。
     *
     * 空输入不抛异常，写 error 让路由进入兜底。
     *
     * @param state 图状态，读取原始 query 和改写句
     * @return QUERY、SUB_QUERIES、ERROR，以及跨轮计数归零
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        // 步骤1：读取用户输入
        String query = state.query();
        // 步骤2：空输入校验 —— 直接标记错误（走兜底），不进入 LLM，并归零跨轮计数（见 perTurnReset）
        if (query == null || query.isBlank()) {
            log.warn("[entry] empty query, route to fallback");
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(WorkflowState.ERROR, "输入内容为空");
            updates.putAll(WorkflowState.perTurnReset());
            return updates;
        }
        // 步骤3：防御性清洗 —— 剔除控制字符（防 prompt 注入/防滥用）并去首尾空白
        String cleaned = query
                .replaceAll("[\\p{Cntrl}]", " ")
                .trim();
        int originalLength = cleaned.length();
        int maxQueryLength = properties.getLimits().getMaxQueryLength();
        boolean truncated = cleaned.length() > maxQueryLength;
        // 步骤4：超长截断 —— 超出上限的部分直接丢弃，保护下游 token 开销
        if (cleaned.length() > maxQueryLength) {
            cleaned = cleaned.substring(0, maxQueryLength);
        }
        log.info("[entry] accepted, queryLength={}, source={}, truncated={}",
                originalLength, state.rewrittenQuery().isBlank() ? "raw" : "rewritten", truncated);
        // 步骤5：返回增量更新：清洗后的输入 + 种入默认子查询（用清洗后 query 与改写句的有效组合；
        //        IntentPlanNode 随后覆盖为规划子查询）+ 跨轮计数归零 + 清空错误标记
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.QUERY, cleaned);
        updates.put(WorkflowState.SUB_QUERIES,
                List.of(state.rewrittenQuery().isBlank() ? cleaned : state.rewrittenQuery()));
        updates.put(WorkflowState.ERROR, "");
        updates.putAll(WorkflowState.perTurnReset());
        return updates;
    }
}
