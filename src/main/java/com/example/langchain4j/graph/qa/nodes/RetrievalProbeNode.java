package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.common.constant.ChatOptions;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.qa.model.QaIntent;
import com.example.langchain4j.graph.qa.support.EvidenceAssessor;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.knowledge.model.KnowledgeRetrievalResult;
import com.example.langchain4j.knowledge.retrieval.VectorSearchService;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 轻量检索探针：先用主查询做一次低成本检索，拿到证据后再决定是否升级完整检索。
 *
 * 处理流程：
 * 1. 取主查询（空则回退有效查询）和探针 topK；
 * 2. 调一次混合检索，得到上下文和命中数；
 * 3. 用 EvidenceAssessor 评估证据置信度；
 * 4. 写入上下文、证据、检索深度和根因；是否继续交给 Router。
 *
 * 该节点不调用 LLM，只负责把“检索到了什么”结构化写入状态；是否继续、是否生成、
 * 是否转人工由 Router 依据证据置信度判断。
 *
 * 出参：CONTEXT、RETRIEVAL_EVIDENCE、RETRIEVAL_DEPTH（固定 probe）、
 * CONTEXT_INCOMPLETE（固定 false）、ROOT_CAUSE。
 */
@Slf4j
@Component
public class RetrievalProbeNode implements NodeAction<WorkflowState> {

    /** 向量检索服务：负责稠密+稀疏混合召回。 */
    private final VectorSearchService vectorSearchService;
    /** 证据评估器：把召回结果转成可判断的置信度和充分性。 */
    private final EvidenceAssessor evidenceAssessor;
    /** 全局配置：探针 topK 等。 */
    private final AgentProperties properties;

    /** 注入检索服务、证据评估和配置。 */
    public RetrievalProbeNode(VectorSearchService vectorSearchService,
                              EvidenceAssessor evidenceAssessor,
                              AgentProperties properties) {
        this.vectorSearchService = vectorSearchService;
        this.evidenceAssessor = evidenceAssessor;
        this.properties = properties;
    }

    /**
     * 能力：做一次低成本检索探针，返回上下文和证据评估；不调用模型。
     *
     * 探针为空不等于知识缺失：完整检索仍可能用子查询补到资料，所以这里只写根因提示。
     *
     * @param state 图状态，读取主查询、意图和可见范围
     * @return CONTEXT、RETRIEVAL_EVIDENCE、RETRIEVAL_DEPTH、CONTEXT_INCOMPLETE、ROOT_CAUSE
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        long start = System.currentTimeMillis();
        String query = state.queryPlan().primaryQuery();
        if (query.isBlank()) {
            query = state.effectiveQuery();
        }
        int topK = Math.max(1, properties.getRetrieval().getProbeTopK());
        KnowledgeRetrievalResult result = vectorSearchService.retrieve(
                query, topK, privateOnly(state));
        WorkflowState.RetrievalEvidence evidence = evidenceAssessor.assess(query, result);

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.CONTEXT, result.context());
        updates.put(WorkflowState.RETRIEVAL_EVIDENCE, evidence);
        updates.put(WorkflowState.RETRIEVAL_DEPTH, "probe");
        updates.put(WorkflowState.CONTEXT_INCOMPLETE, false);
        if (!result.hasContext() && QaIntent.KNOWLEDGE_QA.equals(state.intent())) {
            // 探针为空只是预判；完整检索仍可能用规划子查询补到资料，最终以完整检索结果为准。
            updates.put(WorkflowState.ROOT_CAUSE, WorkflowState.ROOT_CAUSE_KNOWLEDGE_MISSING);
        } else {
            updates.put(WorkflowState.ROOT_CAUSE, "");
        }
        log.info("[retrieval-probe] cost={}ms, queryLength={}, topK={}, contextLength={}, hits={}, confidence={}, sufficient={}, reason={}",
                System.currentTimeMillis() - start, query.length(), topK, result.context().length(),
                result.hitCount(), evidence.confidence(), evidence.sufficient(), evidence.reason());
        return updates;
    }

    /** 能力：判断本次是否只检索当前用户私有知识库。 */
    private boolean privateOnly(WorkflowState state) {
        return ChatOptions.VISIBILITY_PRIVATE.equals(state.visibility());
    }
}
