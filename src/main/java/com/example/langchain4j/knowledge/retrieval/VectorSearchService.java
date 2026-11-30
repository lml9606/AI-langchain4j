package com.example.langchain4j.knowledge.retrieval;

import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.common.metrics.AgentMetrics;
import com.example.langchain4j.common.trace.TraceSpan;
import com.example.langchain4j.common.trace.TraceSupport;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.knowledge.embedding.EmbeddingService;
import com.example.langchain4j.knowledge.embedding.SparseEmbeddingService;
import com.example.langchain4j.knowledge.entity.KnowledgeChunk;
import com.example.langchain4j.knowledge.mapper.KnowledgeChunkMapper;
import com.example.langchain4j.knowledge.model.KnowledgeRetrievalResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 混合检索服务：稠密语义（BGE-M3 + pgvector 余弦）与稀疏词权重（jieba 分词 + hashing → sparsevec 内积）
 * 双通道召回，RRF 融合排序。
 *
 * 单通道可独立降级：稠密通道嵌入/DB 故障、稀疏通道分词/DB 故障均返回空列表（fail-open），
 * 双通道均空才整体降级为空（上游按无结果处理）。
 */
@Slf4j
@Service
public class VectorSearchService {

    /** 查询中的英文技术标识符：只提取含大写或数字的词，避免把 Java 这类泛词当成强排序信号。 */
    private static final Pattern TECHNICAL_IDENTIFIER =
            Pattern.compile("(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9_.+#-]*)(?![A-Za-z0-9_])");

    private final KnowledgeChunkMapper knowledgeChunkMapper;
    private final EmbeddingService embeddingService;
    private final SparseEmbeddingService sparseEmbeddingService;
    private final AgentProperties properties;
    private final AgentMetrics metrics;
    /** 链路追踪：检索是链路里最容易被低估的耗时点，单独成 span。 */
    private final TraceSupport traceSupport;

    /** 注入知识块查询、稠密/稀疏嵌入服务、Agent 配置、指标采集器与链路追踪。 */
    public VectorSearchService(KnowledgeChunkMapper knowledgeChunkMapper, EmbeddingService embeddingService,
                               SparseEmbeddingService sparseEmbeddingService, AgentProperties properties,
                               AgentMetrics metrics, TraceSupport traceSupport) {
        this.knowledgeChunkMapper = knowledgeChunkMapper;
        this.embeddingService = embeddingService;
        this.sparseEmbeddingService = sparseEmbeddingService;
        this.properties = properties;
        this.metrics = metrics;
        this.traceSupport = traceSupport;
    }

    /** 使用默认可见范围检索指定条数的知识块。 */
    public List<KnowledgeChunk> search(String query, int topK) {
        return search(query, topK, false);
    }

    /**
     * 混合检索相关知识块：稠密 + 稀疏双通道召回后 RRF 融合，返回 topK。
     *
     * 用户隔离：当前身份取自 {@link UserContext}（HTTP 线程直查或图执行线程透传）；
     * 无身份上下文（null）时仅可见公共库（user_id IS NULL），安全默认宁缺勿滥。
     *
     * @param query       查询文本
     * @param topK        返回条数
     * @param privateOnly 仅检索本人知识（visibility=private），不再含公共库
     * @return 相关块列表；双通道均失败时返回空列表（fail-open，由调用方降级）
     */
    public List<KnowledgeChunk> search(String query, int topK, boolean privateOnly) {
        return searchScored(query, topK, privateOnly).stream()
                .map(ScoredChunk::chunk)
                .toList();
    }

    /**
     * 检索并返回结构化结果：上下文 + 命中数 + RRF 最高分。
     * 供证据优先链路判断是否需要升级完整检索；普通调用仍可使用 {@link #searchContext}。
     */
    public KnowledgeRetrievalResult retrieve(String query, int topK, boolean privateOnly) {
        return retrieve(query, topK, privateOnly, properties.getRetrieval().getContextBudget());
    }

    /**
     * 按指定上下文预算检索：复合问题按子问题分配预算时使用，避免单个子问题挤占全部上下文。
     *
     * @param contextBudget 本次检索装配置信上下文字符上限
     */
    public KnowledgeRetrievalResult retrieve(String query, int topK, boolean privateOnly,
                                             int contextBudget) {
        // 只包一次检索入口：内部分支（稠密/稀疏/融合）不单独建 span，避免节点过多
        try (TraceSpan span = traceSupport.startSpan("retrieval.search")) {
            span.tag("private", String.valueOf(privateOnly))
                    .tag("topK", String.valueOf(topK));
            try {
                KnowledgeRetrievalResult result = retrieveInternal(query, topK, privateOnly, contextBudget);
                if (result != null) {
                    span.tagHigh("hits", String.valueOf(result.hitCount()));
                }
                return result;
            } catch (RuntimeException e) {
                span.error(e);
                throw e;
            }
        }
    }

    /** 实际检索逻辑：双通道召回、RRF 融合与上下文装配；span 由外层统一管理。 */
    private KnowledgeRetrievalResult retrieveInternal(String query, int topK, boolean privateOnly,
                                                      int contextBudget) {
        List<ScoredChunk> hits = searchScored(query, topK, privateOnly);
        if (hits.isEmpty()) {
            return KnowledgeRetrievalResult.empty();
        }
        List<KnowledgeChunk> chunks = hits.stream().map(ScoredChunk::chunk).toList();
        double topFusionScore = hits.stream()
                .mapToDouble(ScoredChunk::score)
                .max()
                .orElse(0.0);
        return new KnowledgeRetrievalResult(
                buildContext(assemble(chunks, contextBudget)), hits.size(), topFusionScore);
    }

    /** 带融合分的检索：内部复用同一套双通道召回与 RRF 融合。 */
    private List<ScoredChunk> searchScored(String query, int topK, boolean privateOnly) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        long start = System.currentTimeMillis();
        String userId = UserContext.get();
        int k = Math.max(1, topK);
        // 步骤1：双通道独立宽召回（各取候选池大小，给 RRF 融合留出排序余地）
        List<KnowledgeChunk> dense = denseSearch(query, userId, privateOnly);
        List<KnowledgeChunk> sparse = sparseSearch(query, userId, privateOnly);
        // 步骤2：先保留完整候选池做词面重排；若过早截断 topK，后面的精确命中没有机会进入父章节装配。
        int candidateLimit = Math.max(k, dense.size() + sparse.size());
        List<ScoredChunk> fused = fuse(dense, sparse, candidateLimit);
        List<ScoredChunk> ranked = rerankByTechnicalIdentifiers(query, fused);
        List<ScoredChunk> result = ranked.stream().limit(k).toList();
        long costMs = System.currentTimeMillis() - start;
        // 技术标识符重排只改变展示顺序；证据置信度仍取原 RRF 最高分，避免精确命中因基础排名低而被误判为弱证据。
        double topScore = result.stream()
                .mapToDouble(ScoredChunk::score)
                .max()
                .orElse(0.0);
        metrics.recordRetrieval(dense.size(), sparse.size(), result.size(), topScore, costMs);
        log.info("[vector] search done, queryLength={}, topK={}, privateOnly={}, dense={}, sparse={}, fused={}, costMs={}",
                query.length(), k, privateOnly, dense.size(), sparse.size(), result.size(),
                costMs);
        return result;
    }

    /** 使用默认条数和默认可见范围检索知识块。 */
    public List<KnowledgeChunk> search(String query) {
        return search(query, properties.getRetrieval().getDefaultTopK());
    }

    /** 稠密通道：BGE-M3 嵌入 + pgvector 余弦检索；嵌入/DB 故障降级为空列表（fail-open，不拖累稀疏通道） */
    private List<KnowledgeChunk> denseSearch(String query, String userId, boolean privateOnly) {
        try {
            float[] queryVector = embeddingService.embed(query);
            return knowledgeChunkMapper.searchSimilar(queryVector,
                    properties.getRetrieval().getFusionPool(),
                    properties.getRetrieval().getDenseMinScore(), userId, privateOnly);
        } catch (Exception e) {
            log.warn("[vector] dense search degraded, queryLength={}, reason={}", query.length(), e.getMessage());
            return List.of();
        }
    }

    /** 稀疏通道：查询分词 → sparsevec 文本 → pgvector 内积检索（专有名词/型号精确命中）；分词/DB 故障降级空列表（fail-open） */
    private List<KnowledgeChunk> sparseSearch(String query, String userId, boolean privateOnly) {
        try {
            String querySparse = sparseEmbeddingService.embed(query);
            if (querySparse == null) {
                // 查询无有效词（纯标点/停用词）：本通道无召回信号，交给稠密通道
                return List.of();
            }
            return knowledgeChunkMapper.searchSparse(querySparse,
                    properties.getRetrieval().getFusionPool(),
                    properties.getRetrieval().getSparseMinScore(), userId, privateOnly);
        } catch (Exception e) {
            log.warn("[vector] sparse search degraded, queryLength={}, reason={}", query.length(), e.getMessage());
            return List.of();
        }
    }

    /**
     * 按查询中的英文技术标识符做稳定重排，不修改 RRF 融合分。
     *
     * 输入为已融合候选和原始查询；输出按“命中标识符数量降序，RRF 分降序”排序的新列表。
     * 查询没有技术标识符时原样返回，保证普通问题不被无依据地改变顺序。
     */
    private List<ScoredChunk> rerankByTechnicalIdentifiers(String query, List<ScoredChunk> candidates) {
        Set<String> identifiers = technicalIdentifiers(query);
        if (identifiers.isEmpty() || candidates.size() < 2) {
            return candidates;
        }
        List<RankedChunk> ranked = new ArrayList<>(candidates.size());
        for (ScoredChunk candidate : candidates) {
            int matched = 0;
            for (String identifier : identifiers) {
                if (containsIdentifier(candidate.chunk().getContent(), identifier)) {
                    matched++;
                }
            }
            ranked.add(new RankedChunk(candidate, matched));
        }
        // 精确标识符先分组、RRF 分只做组内排序：技术题里 G1、TLAB、MethodHandle 往往比泛化语义词更有区分度。
        ranked.sort((left, right) -> {
            int byIdentifier = Integer.compare(right.matched(), left.matched());
            return byIdentifier != 0
                    ? byIdentifier
                    : Double.compare(right.chunk().score(), left.chunk().score());
        });
        return ranked.stream().map(RankedChunk::chunk).toList();
    }

    /**
     * 从查询提取需要精确匹配的英文技术标识符。
     *
     * 仅保留含数字、全大写缩写或内部大写的单词，例如 G1、JDK、TLAB、HashMap；
     * 普通首字母大写单词 Java 不计入，避免所有 Java 题得到相同加分。
     */
    private Set<String> technicalIdentifiers(String query) {
        Set<String> identifiers = new java.util.LinkedHashSet<>();
        Matcher matcher = TECHNICAL_IDENTIFIER.matcher(query);
        while (matcher.find()) {
            String term = matcher.group(1);
            if (isTechnicalIdentifier(term)) {
                identifiers.add(term.toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(identifiers);
    }

    /** 判断单词是否是技术标识符：含数字，或至少有一个非首字母的大写字符。 */
    private boolean isTechnicalIdentifier(String term) {
        boolean hasDigit = false;
        boolean hasInternalUppercase = false;
        for (int i = 0; i < term.length(); i++) {
            char ch = term.charAt(i);
            hasDigit |= Character.isDigit(ch);
            hasInternalUppercase |= i > 0 && Character.isUpperCase(ch);
        }
        return term.length() >= 2 && (hasDigit || hasInternalUppercase);
    }

    /**
     * 判断文本是否包含完整技术标识符，避免 G1 误命中 G10。
     *
     * content 为空时返回 false；identifier 已在调用前转小写。
     */
    private boolean containsIdentifier(String content, String identifier) {
        if (content == null || content.isBlank()) {
            return false;
        }
        String normalized = content.toLowerCase(Locale.ROOT);
        int from = 0;
        while (from <= normalized.length() - identifier.length()) {
            int index = normalized.indexOf(identifier, from);
            if (index < 0) {
                return false;
            }
            int before = index - 1;
            int after = index + identifier.length();
            boolean leftBoundary = before < 0 || !isAsciiWord(normalized.charAt(before));
            boolean rightBoundary = after >= normalized.length() || !isAsciiWord(normalized.charAt(after));
            if (leftBoundary && rightBoundary) {
                return true;
            }
            from = index + 1;
        }
        return false;
    }

    /** ASCII 单词字符边界；中文、空白和标点都可作为技术标识符边界。 */
    private boolean isAsciiWord(char ch) {
        return ch == '_' || ch >= '0' && ch <= '9'
                || ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z';
    }

    /**
     * RRF 融合：score = Σ 1/(k + rank)，rank 从 1 起，两路分数叠加后降序取候选池。
     * 单路为空时按同一 RRF 量纲折算排名；候选池会在技术标识符重排后再截断为调用方 topK。
     */
    private List<ScoredChunk> fuse(List<KnowledgeChunk> dense, List<KnowledgeChunk> sparse, int candidateLimit) {
        if (dense.isEmpty() && sparse.isEmpty()) {
            return List.of();
        }
        if (dense.isEmpty()) {
            return rankOnly(sparse, candidateLimit);
        }
        if (sparse.isEmpty()) {
            return rankOnly(dense, candidateLimit);
        }
        Map<Long, Double> scores = new LinkedHashMap<>();
        Map<Long, KnowledgeChunk> byId = new LinkedHashMap<>();
        accumulate(scores, byId, dense);
        accumulate(scores, byId, sparse);
        return scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(candidateLimit)
                .map(e -> new ScoredChunk(byId.get(e.getKey()), e.getValue()))
                .toList();
    }

    /** 单通道结果没有融合分：按排名折算同一量纲的 RRF 分，保证证据评估可比较。 */
    private List<ScoredChunk> rankOnly(List<KnowledgeChunk> chunks, int topK) {
        List<ScoredChunk> result = new ArrayList<>();
        int rrfK = properties.getRetrieval().getRrfK();
        int rank = 1;
        for (KnowledgeChunk chunk : chunks) {
            if (result.size() >= topK) {
                break;
            }
            if (chunk != null && chunk.getId() != null) {
                result.add(new ScoredChunk(chunk, 1.0 / (rrfK + rank)));
            }
            rank++;
        }
        return result;
    }

    /** 单路累加 RRF 分：rank 从 1 递增；两路同命中同一 id 时分数叠加（共同认可的信号被放大） */
    private void accumulate(Map<Long, Double> scores, Map<Long, KnowledgeChunk> byId, List<KnowledgeChunk> chunks) {
        int rrfK = properties.getRetrieval().getRrfK();
        int rank = 1;
        for (KnowledgeChunk chunk : chunks) {
            if (chunk == null || chunk.getId() == null) {
                continue;
            }
            scores.put(chunk.getId(), scores.getOrDefault(chunk.getId(), 0.0) + 1.0 / (rrfK + rank));
            byId.putIfAbsent(chunk.getId(), chunk);
            rank++;
        }
    }

    /**
     * 检索并父子装配上下文：命中子块 → 按 parent_id 取父块整章（同 title 相邻组拼接补长章节漏），
     * 装配结果按预算截断后用空行分隔拼接；无结果返回空串供 prompt 组装降级。
     *
     * @param topK 检索命中数（默认取 agent.retrieval.default-top-k）
     */
    public String searchContext(String query, int topK) {
        return searchContext(query, topK, false);
    }

    /** 使用默认条数和默认可见范围检索并组装上下文。 */
    public String searchContext(String query) {
        return searchContext(query, properties.getRetrieval().getDefaultTopK(), false);
    }

    /**
     * 检索并父子装配上下文：命中子块 → 按 parent_id 取父块整章（同 title 相邻组拼接补长章节漏），
     * 装配结果按预算截断后用空行分隔拼接；无结果返回空串供 prompt 组装降级。
     *
     * @param topK        检索命中数（默认取 agent.retrieval.default-top-k）
     * @param privateOnly 仅检索本人知识（visibility=private）
     */
    public String searchContext(String query, int topK, boolean privateOnly) {
        return retrieve(query, topK, privateOnly).context();
    }

    /**
     * 父子分块装配：检索命中子块后，按 parent_id 取父块整章上下文装配。
     *
     * - 新数据（parentId 非空）→ 取父块；父块 title 非空再取同 title 父块组按 id 序拼接
     *       （长章节被拆成多父块时整组找回）；
     * - 孤儿子块（存量数据 parentId=null）→ 退化为子块原文；
     * - 多个命中指向同一逻辑章节 → 只装配一次（同文档同版本同 title 去重）；
     * - 单组受 parent-context-budget 限额，总数受 max-parents 限额，总长受 context-budget 限额。
     *
     * 父块查询失败降级为子块原文（fail-open，不阻断主流程）。
     */
    public List<KnowledgeChunk> assemble(List<KnowledgeChunk> hits) {
        return assemble(hits, properties.getRetrieval().getContextBudget());
    }

    /**
     * 带显式预算的父子分块装配：复合问题每个子查询使用独立预算。
     *
     * @param hits          命中的子块
     * @param contextBudget 本次装配总字符预算
     */
    public List<KnowledgeChunk> assemble(List<KnowledgeChunk> hits, int contextBudget) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        String userId = UserContext.get();
        int budget = Math.max(1, contextBudget);
        int maxParents = Math.max(1, properties.getRetrieval().getMaxParents());
        int perParentBudget = properties.getRetrieval().getParentContextBudget();
        List<KnowledgeChunk> assembled = new ArrayList<>();
        Set<String> seenGroups = new HashSet<>();
        int used = 0;
        for (KnowledgeChunk hit : hits) {
            if (hit == null || hit.getContent() == null) {
                continue;
            }
            if (assembled.size() >= maxParents) {
                break;
            }
            int remaining = budget - used;
            if (remaining <= 0) {
                break;
            }
            // 单个父块组单独限额：防止第一个大章节吃掉全部预算，后续主题无上下文可用
            int cap = perParentBudget > 0 ? Math.min(remaining, perParentBudget) : remaining;
            ParentContext context = resolveParentContext(hit, userId, cap);
            if (context == null || context.text() == null || context.text().isBlank()) {
                continue;
            }
            // 逻辑章节去重：长章节拆成多个同 title 父块时，只装配一次，避免重复内容挤压其他主题
            if (!seenGroups.add(context.key())) {
                continue;
            }
            used += context.text().length();
            KnowledgeChunk ctx = new KnowledgeChunk();
            ctx.setContent(context.text());
            assembled.add(ctx);
        }
        return assembled;
    }

    /** 解析命中块的装配原文：新数据取父块（同 title 相邻组按命中块优先拼接），查询失败 fail-open 降级子块原文 */
    private ParentContext resolveParentContext(KnowledgeChunk hit, String userId, int budget) {
        if (hit.getParentId() == null) {
            return new ParentContext("c:" + hit.getId(), truncate(hit.getContent(), budget));
        }
        try {
            KnowledgeChunk parent = knowledgeChunkMapper.selectParentById(hit.getParentId(), userId);
            if (parent == null || parent.getContent() == null) {
                return new ParentContext("p:" + hit.getParentId(), truncate(hit.getContent(), budget));
            }
            String sectionKey = sectionKey(parent);
            if (parent.getTitle() == null || parent.getTitle().isBlank()) {
                return new ParentContext(sectionKey, truncate(parent.getContent(), budget));
            }
            // 同文档 + 同版本 + 同 title 父块组：长章节拆多父块时整组找回；id 相邻连续段再防重复章节误拼
            List<KnowledgeChunk> group = knowledgeChunkMapper.selectParentsByTitle(
                    parent.getTitle(), userId, parent.getDocumentId(), parent.getVersion());
            List<KnowledgeChunk> contiguous = contiguousGroup(group, parent.getId());
            if (contiguous.size() <= 1) {
                return new ParentContext(sectionKey, truncate(parent.getContent(), budget));
            }
            return new ParentContext(sectionKey, assembleAdjacentGroup(contiguous, parent.getId(), budget));
        } catch (Exception e) {
            log.warn("[vector] parent assembly degraded, parentId={}, reason={}", hit.getParentId(), e.getMessage());
            return new ParentContext("p:" + hit.getParentId(), truncate(hit.getContent(), budget));
        }
    }

    /** 逻辑章节去重键：同文档同版本的多个父块片段归为同一组；旧数据无 documentId 时退回父块 ID */
    private String sectionKey(KnowledgeChunk parent) {
        if (parent.getDocumentId() != null && parent.getTitle() != null) {
            return "s:" + parent.getDocumentId() + ":" + parent.getVersion() + ":" + parent.getTitle();
        }
        return "p:" + parent.getId();
    }

    /**
     * 同 title 相邻父块组装配：命中父块先完整入预算，再按距离向左右补相邻块，最后按 id 还原文档顺序。
     * 相邻块放不下时停止该方向，避免跳过中间块导致上下文断裂。
     */
    private String assembleAdjacentGroup(List<KnowledgeChunk> group, Long hitParentId, int budget) {
        int hitIndex = -1;
        for (int i = 0; i < group.size(); i++) {
            if (group.get(i) != null && hitParentId.equals(group.get(i).getId())) {
                hitIndex = i;
                break;
            }
        }
        if (hitIndex < 0) {
            return "";
        }
        String hitContent = group.get(hitIndex).getContent();
        if (hitContent == null) {
            return "";
        }
        if (hitContent.length() >= budget) {
            return hitContent.substring(0, budget);
        }
        int used = hitContent.length();
        int left = hitIndex - 1;
        int right = hitIndex + 1;
        boolean canLeft = true;
        boolean canRight = true;
        while (canLeft || canRight) {
            boolean progressed = false;
            if (canLeft) {
                if (left < 0) {
                    canLeft = false;
                } else {
                    String content = group.get(left).getContent();
                    if (content != null && used + 2 + content.length() <= budget) {
                        used += 2 + content.length();
                        left--;
                        progressed = true;
                    } else {
                        canLeft = false;
                    }
                }
            }
            if (canRight) {
                if (right >= group.size()) {
                    canRight = false;
                } else {
                    String content = group.get(right).getContent();
                    if (content != null && used + 2 + content.length() <= budget) {
                        used += 2 + content.length();
                        right++;
                        progressed = true;
                    } else {
                        canRight = false;
                    }
                }
            }
            if (!progressed) {
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = left + 1; i < right; i++) {
            String content = group.get(i).getContent();
            if (content == null) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append(content);
        }
        return sb.toString();
    }

    /** 按剩余预算截断原文；null 视为空串 */
    private String truncate(String text, int budget) {
        if (text == null) {
            return "";
        }
        return text.length() <= budget ? text : text.substring(0, budget);
    }

    /**
     * 取包含目标 id 的相邻连续段：长章节拆块 id 连续，断开的同 title 块（跨文档/重复章节）不混拼。
     * 无目标返回空列表（调用方退化单父块）。
     */
    private List<KnowledgeChunk> contiguousGroup(List<KnowledgeChunk> group, Long targetId) {
        if (group == null || group.isEmpty()) {
            return List.of();
        }
        int index = -1;
        for (int i = 0; i < group.size(); i++) {
            if (group.get(i) != null && targetId.equals(group.get(i).getId())) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return List.of();
        }
        int left = index;
        while (left > 0 && adjacent(group.get(left - 1), group.get(left))) {
            left--;
        }
        int right = index;
        while (right < group.size() - 1 && adjacent(group.get(right), group.get(right + 1))) {
            right++;
        }
        return new ArrayList<>(group.subList(left, right + 1));
    }

    /** 相邻判定：id 差 1 且均非空（同文档连续插入的父块） */
    private boolean adjacent(KnowledgeChunk a, KnowledgeChunk b) {
        return a != null && b != null && a.getId() != null && b.getId() != null
                && a.getId() + 1 == b.getId();
    }

    /** 父块装配结果：key 为逻辑章节去重键，text 为实际放入上下文的文本 */
    private record ParentContext(String key, String text) {
    }

    /** 带融合分的命中块：score 仅用于本轮证据强弱评估，不写入实体。 */
    private record ScoredChunk(KnowledgeChunk chunk, double score) {
    }

    /** 技术标识符重排中间结果：matched 为命中的不同查询标识符数量。 */
    private record RankedChunk(ScoredChunk chunk, int matched) {
    }

    /** 拼接检索上下文；无结果返回空串，供 prompt 组装降级 */
    public String buildContext(List<KnowledgeChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            KnowledgeChunk chunk = chunks.get(i);
            if (chunk == null || chunk.getContent() == null) {
                continue;
            }
            sb.append(chunk.getContent()).append("\n\n");
        }
        return sb.toString().trim();
    }
}
