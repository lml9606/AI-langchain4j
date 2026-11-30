package com.example.langchain4j.graph.qa.nodes;

import com.example.langchain4j.common.constant.ChatOptions;
import com.example.langchain4j.common.context.Allocation;
import com.example.langchain4j.common.context.BlockType;
import com.example.langchain4j.common.context.ContextAssembler;
import com.example.langchain4j.common.context.ContextBlock;
import com.example.langchain4j.common.context.ContextScene;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.graph.qa.support.EvidenceAssessor;
import com.example.langchain4j.graph.state.WorkflowState;
import com.example.langchain4j.knowledge.model.KnowledgeRetrievalResult;
import com.example.langchain4j.knowledge.retrieval.VectorSearchService;
import com.example.langchain4j.llm.LlmGateway;
import com.example.langchain4j.llm.model.LlmRequest;
import com.example.langchain4j.prompt.PromptTemplates;
import com.example.langchain4j.prompt.PromptTemplateService;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 完整检索节点：只由证据路由按需升级进入，负责多子查询召回与证据重评。
 *
 * 处理流程：
 * 1. 判断本次是普通完整检索，还是质检失败后的纠错重查；
 * 2. 确定查询集合（主查询 + 子查询，或改写后的单查询）与 topK；
 * 3. 按每查询预算和总预算分别召回，合并成检索上下文；
 * 4. 用 EvidenceAssessor 做结构化评估，写入证据、深度、是否不完整和根因。
 *
 * 按计划检索时遍历 IntentPlanNode 产出的主查询和子查询，分别召回后合并上下文；
 * 质检发现回答与资料矛盾时，根据失败原因改写查询后替换上下文。完整检索最多执行一次，
 * 检索后立即用 {@link EvidenceAssessor} 做结构化评估，路由据此生成或转人工。
 *
 * 出参：CONTEXT 检索上下文、RETRIEVAL_EVIDENCE 证据评估、RETRIEVAL_DEPTH 检索深度、
 * CONTEXT_INCOMPLETE 是否不完整、ROOT_CAUSE 根因。
 */
@Slf4j
@Component
public class RetrievalNode implements NodeAction<WorkflowState> {

    /** 向量检索服务：负责稠密+稀疏混合召回。 */
    private final VectorSearchService vectorSearchService;
    /** 模型调用入口，仅在纠错重查时用来改写查询。 */
    private final LlmGateway llmGateway;
    /** 提示词模板：DB 配置优先，缺失时回退代码默认值。 */
    private final PromptTemplateService promptTemplateService;
    /** 证据评估器：检索后判断资料是否足够支撑回答。 */
    private final EvidenceAssessor evidenceAssessor;
    /** 全局配置：topK、上下文预算、复合问题预算等。 */
    private final AgentProperties properties;
    /** 上下文预算装配器：纠错重查输入超预算时回退原查询。 */
    private final ContextAssembler contextAssembler;

    /** 注入检索、模型、模板、证据评估、配置和上下文预算。 */
    public RetrievalNode(VectorSearchService vectorSearchService, LlmGateway llmGateway,
                         PromptTemplateService promptTemplateService,
                         EvidenceAssessor evidenceAssessor,
                         AgentProperties properties,
                         ContextAssembler contextAssembler) {
        this.vectorSearchService = vectorSearchService;
        this.llmGateway = llmGateway;
        this.promptTemplateService = promptTemplateService;
        this.evidenceAssessor = evidenceAssessor;
        this.properties = properties;
        this.contextAssembler = contextAssembler;
    }

    /**
     * 能力：执行一次完整检索或纠错重查，返回检索上下文和证据评估。
     *
     * 检索失败不抛异常：召回为空时保留空上下文，由证据评估和路由决定转人工。
     *
     * @param state 图状态，读取有效查询、查询计划、风险和质检失败原因
     * @return CONTEXT、RETRIEVAL_EVIDENCE、RETRIEVAL_DEPTH、CONTEXT_INCOMPLETE、ROOT_CAUSE
     */
    @Override
    public Map<String, Object> apply(WorkflowState state) {
        long start = System.currentTimeMillis();
        boolean requery = ValidateNode.ISSUE_GROUNDING.equals(state.validation().issue());
        List<String> queries = requery
                ? List.of(resolveSearchQuery(state))
                : retrievalQueries(state);
        int topK = topK(state);
        int perQueryBudget = perQueryContextBudget(queries.size());
        int totalBudget = totalContextBudget(queries.size());

        StringBuilder merged = new StringBuilder();
        int hitCount = 0;
        double topScore = 0.0;
        int matchedQueries = 0;
        for (String query : queries) {
            KnowledgeRetrievalResult part = vectorSearchService.retrieve(
                    query, topK, privateOnly(state), perQueryBudget);
            hitCount += part.hitCount();
            topScore = Math.max(topScore, part.topScore());
            if (!part.hasContext()) {
                continue;
            }
            if (queries.size() > 1) {
                if (!merged.isEmpty()) {
                    merged.append('\n');
                }
                merged.append("【子问题 ").append(matchedQueries + 1).append("：")
                      .append(query).append("】\n");
            }
            if (!merged.isEmpty() && !merged.toString().endsWith("\n")) {
                merged.append('\n');
            }
            merged.append(part.context());
            matchedQueries++;
        }

        String context = merged.length() > totalBudget
                ? merged.substring(0, totalBudget) : merged.toString();
        WorkflowState.RetrievalEvidence evidence = evidenceAssessor.assess(
                state.effectiveQuery(), new KnowledgeRetrievalResult(context, hitCount, topScore));
        String rootCause = resolveRootCause(state, context, queries.size());

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put(WorkflowState.CONTEXT, context);
        updates.put(WorkflowState.RETRIEVAL_EVIDENCE, evidence);
        updates.put(WorkflowState.RETRIEVAL_DEPTH, requery ? "requery" : "full");
        updates.put(WorkflowState.CONTEXT_INCOMPLETE, !context.isBlank() && !evidence.sufficient());
        updates.put(WorkflowState.ROOT_CAUSE, rootCause);
        log.info("[retrieval-full] cost={}ms, requery={}, queries={}, matchedQueries={}, topK={}, perQueryBudget={}, totalBudget={}, visibility={}, contextLength={}, hits={}, confidence={}, sufficient={}, rootCause={}",
                System.currentTimeMillis() - start, requery, queries.size(), matchedQueries, topK,
                perQueryBudget, totalBudget, state.visibility(), context.length(), hitCount, evidence.confidence(),
                evidence.sufficient(), rootCause);
        return updates;
    }

    /** 完整检索查询集合：优先使用规划的多个子查询；空规划回退有效查询。 */
    private List<String> retrievalQueries(WorkflowState state) {
        Set<String> queries = new LinkedHashSet<>();
        for (String query : state.subQueries()) {
            if (query != null && !query.isBlank()) {
                queries.add(query.trim());
            }
        }
        if (queries.isEmpty()) {
            String primary = state.queryPlan().primaryQuery();
            queries.add(primary.isBlank() ? state.effectiveQuery() : primary);
        }
        return List.copyOf(queries);
    }

    /** 根因：完整检索仍为空 → 知识缺失；多子查询命中 → 问题复杂；普通命中不写根因。 */
    private String resolveRootCause(WorkflowState state, String context, int queryCount) {
        if (context == null || context.isBlank()) {
            return WorkflowState.ROOT_CAUSE_KNOWLEDGE_MISSING;
        }
        if (queryCount > 1 || state.queryPlan().requiresFullRetrieval()) {
            return WorkflowState.ROOT_CAUSE_COMPLEX_QUERY;
        }
        // 探针为空时曾预写 KNOWLEDGE_MISSING；完整检索已命中后必须清掉，否则会把成功路径误报为知识缺失。
        return "";
    }

    /** auto 使用完整检索候选数，deep 放宽。 */
    private int topK(WorkflowState state) {
        AgentProperties.Retrieval retrieval = properties.getRetrieval();
        return Math.max(1, ChatOptions.ANSWER_MODE_DEEP.equals(state.answerMode())
                ? retrieval.getDeepTopK() : retrieval.getFullTopK());
    }

    /** 复合问题每个子查询独立预算；单查询沿用常规上下文预算。 */
    private int perQueryContextBudget(int queryCount) {
        AgentProperties.Retrieval retrieval = properties.getRetrieval();
        int budget = queryCount > 1
                ? retrieval.getCompoundPerQueryContextBudget()
                : retrieval.getContextBudget();
        return Math.max(1, budget);
    }

    /** 多子查询合并后的总预算，防止子查询数量增加后上下文线性膨胀。 */
    private int totalContextBudget(int queryCount) {
        AgentProperties.Retrieval retrieval = properties.getRetrieval();
        int budget = queryCount > 1
                ? retrieval.getCompoundContextBudget()
                : retrieval.getContextBudget();
        return Math.max(1, budget);
    }

    /** 能力：判断本次是否只检索当前用户私有知识库。 */
    private boolean privateOnly(WorkflowState state) {
        return ChatOptions.VISIBILITY_PRIVATE.equals(state.visibility());
    }

    /**
     * 纠错重查查询：根据质检失败原因让 LLM 改写，失败时回退有效查询。
     */
    private String resolveSearchQuery(WorkflowState state) {
        // 原查询和失败原因都属于本轮输入，放在强制块里，不参与裁剪
        Allocation allocation = contextAssembler.allocate(ContextScene.REQUERY, List.of(
                ContextBlock.of(BlockType.QUERY, List.of(
                        "原查询：\n" + state.effectiveQuery(),
                        "质检失败原因：\n" + (state.validation().reason() == null
                                ? "" : state.validation().reason())))));
        // 纠错重查只是优化项，超预算时退回原查询，不影响主链路
        if (allocation.failed()) {
            log.warn("[requery] context budget failed, fallback to original query: {}",
                    allocation.errorMessage());
            return state.effectiveQuery();
        }
        String userPrompt = allocation.content(BlockType.QUERY);
        try {
            String refined = llmGateway.generate(LlmRequest.of(state.model(),
                    promptTemplateService.resolve("REQUERY_SYSTEM", PromptTemplates.REQUERY_SYSTEM),
                    userPrompt).scene("requery")).text();
            String cleaned = clean(refined);
            if (!cleaned.isBlank()) {
                log.info("[retrieval-full] requery refined, queryLength={}, refinedLength={}",
                        state.effectiveQuery().length(), cleaned.length());
                return cleaned;
            }
        } catch (Exception e) {
            log.warn("[retrieval-full] requery llm failed, fallback to original query: {}", e.getMessage());
        }
        return state.effectiveQuery();
    }

    /** 能力：清洗模型输出，去掉控制字符和首尾空白。 */
    private String clean(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cntrl}]", " ").trim();
    }
}
