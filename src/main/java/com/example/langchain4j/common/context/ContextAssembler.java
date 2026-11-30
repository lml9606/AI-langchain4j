package com.example.langchain4j.common.context;

import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.util.TokenEstimator;
import com.example.langchain4j.config.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 上下文预算装配器：把“各块各自截断”换成“按一次调用的总预算统一分配”。
 *
 * 解决的问题：一次调用要同时放系统提示词、用户问题、检索资料、历史、摘要、记忆，
 * 各块自己截断时没人知道总量，最终可能超出模型窗口。本类先算总账，再按优先级分。
 *
 * 分七步，顺序固定；前六步只改账本，第七步才真正裁剪内容：
 * 1. 合并同类型块，估算每块需要多少 token（cost）；
 * 2. 强制块（system/query/answer）先全额扣，装不下返回失败，绝不截断；
 * 3. 其余块按保底各拿一份，内容不足保底的只拿实际大小；
 * 4. 保底之和超预算时，按 {@link #DEGRADE_ORDER} 从低价值块开始回收，直到不欠；
 * 5. 有富余时按权重在“还缺额度”的块之间迭代补发，封顶在各自缺口；
 * 6. 仍有剩余全部给弹性块（历史），再剩就是空闲额度 slack；
 * 7. 按各块最终额度裁剪内容：头部型保留前缀，历史保留后缀。
 *
 * 用法：每个 LLM 调用点在拼 prompt 前调用 {@link #allocate}，只传本次真实存在的块；
 * 拿到结果先判断 {@code failed()}，成功再用 content(type)/segments(type) 取内容。
 *
 * 降级顺序写死在本类里（记忆 → 摘要 → 历史 → 工具 → 证据 → 检索），不开放配置：
 * 这个顺序配错会直接造成回答质量事故，属于代码级约束而不是运营参数。
 *
 * 线程安全：本类没有可变状态，可作为单例复用；每次调用只操作方法内的局部变量。
 */
@Slf4j
@Component
public class ContextAssembler {

    /** 降级顺序：价值从低到高，预算不足时先牺牲排在前面的块。 */
    private static final List<BlockType> DEGRADE_ORDER = List.of(
            BlockType.MEMORY, BlockType.SUMMARY, BlockType.HISTORY,
            BlockType.TOOLS, BlockType.EVIDENCE, BlockType.RETRIEVAL);

    /** 片段之间的分隔符开销，按 1 token 估算，避免多片段拼接时轻微超预算。 */
    private static final int SEGMENT_SEPARATOR_TOKENS = 1;

    private final Map<ContextScene, ContextProfile> profiles;
    private final ContextProfile fallbackProfile;

    /**
     * 从配置构建各场景预算档位；未单独配置的场景使用 default-total-tokens。
     *
     * @param properties 全局配置；传 null 时退化为 8000 token 的默认档位，保证构造不会失败
     */
    public ContextAssembler(AgentProperties properties) {
        AgentProperties.Context context = properties == null ? null : properties.getContext();
        this.profiles = Map.copyOf(buildProfiles(context));
        this.fallbackProfile = buildFallback(context);
    }

    /**
     * 执行一次预算分配。
     *
     * 纯计算：不修改传入的块，不调用外部服务，同一输入必然得到同一输出。
     *
     * @param scene  调用场景，决定本次的总预算、块权重和保底（见 ContextProfile）
     * @param blocks 本次真实存在的块；不传的块不参与分配，预算自动让给其他块
     * @return 成功时含每块保留的片段、用量和丢弃说明；
     *         失败时 success=false、errorCode=CONTEXT_TOO_LONG，调用方必须降级而不是继续调模型
     */
    public Allocation allocate(ContextScene scene, List<ContextBlock> blocks) {
        // 本次调用的预算档位：总预算、各块权重和保底都由它决定；未配置的场景用默认档
        ContextProfile profile = profiles.getOrDefault(scene, fallbackProfile);

        // 步骤1：合并输入块，得到本次真正参与分配的内容。
        // 同类型只保留第一次出现，避免调用点重复传同一块、预算被扣两次
        Map<BlockType, List<String>> segments = merge(blocks);
        // cost：每块内容实际需要多少 token，是后续所有比较的“需求”基准
        Map<BlockType, Integer> cost = measure(segments);

        // give：每块最终分到多少 token；步骤3、4、5 反复读写，步骤7 按它裁剪内容
        Map<BlockType, Integer> give = new EnumMap<>(BlockType.class);
        // remaining：钱包余额，初始等于总预算；每分出一笔就减少，步骤3 后可能暂时为负
        int remaining = profile.totalTokens();

        // 步骤2：强制块（system/query/answer）先全额扣，不参与竞争。
        // 装不下说明输入本身超限，返回失败而不是截断 system 或用户问题
        for (Map.Entry<BlockType, Integer> entry : cost.entrySet()) {
            if (entry.getKey().mandatory()) {
                give.put(entry.getKey(), entry.getValue());
                remaining -= entry.getValue();
            }
        }
        if (remaining < 0) {
            // 强制块自己就装不下：没有可裁的空间，返回失败交给调用方决定降级方式。
            // 需要总量 = 总预算 - 负余额
            Allocation failure = Allocation.failure(scene, profile.totalTokens(),
                    profile.totalTokens() - remaining);
            log.warn(failure.logLine());
            return failure;
        }

        // 步骤3：其余块各拿一份保底。用 min(保底, 实际内容) 避免虚记额度；
        // 这里故意不检查 remaining，允许暂时为负，由步骤4 统一回收，
        // 从而保证结果与遍历顺序无关
        // allocatable：所有非强制块，步骤5、6 直接复用，避免重复过滤
        List<BlockType> allocatable = new ArrayList<>();
        for (Map.Entry<BlockType, Integer> entry : cost.entrySet()) {
            BlockType type = entry.getKey();
            if (type.mandatory()) {
                continue;
            }
            allocatable.add(type);
            // floor：这块的最低额度；内容比保底还少时只给实际大小
            int floor = Math.min(profile.minimumOf(type), entry.getValue());
            give.put(type, floor);
            remaining -= floor;
        }

        // 步骤4：保底之和超预算时，按固定牺牲顺序回收已发出的额度，直到不欠。
        // 回收后余额精确归零，因此这条路径上步骤5、6 分不到任何钱
        if (remaining < 0) {
            remaining = degrade(give, remaining);
        }

        // 步骤5：有富余时按权重在“内容还没装满”的块之间迭代补发；
        // 返回值是补发后仍然没花掉的余额
        remaining = distributeByWeight(give, cost, allocatable, remaining, profile);

        // 步骤6：剩余零头全给弹性块（历史）；没有弹性块或它已装满，就留在余额里记为空闲额度
        remaining = fillElastic(give, cost, allocatable, remaining);

        // 步骤7：按各块最终额度裁剪内容——前六步只算账，这一步才真正动文本
        // kept：每块最终保留的片段
        Map<BlockType, List<String>> kept = new EnumMap<>(BlockType.class);
        // used：每块实际占用（裁剪后重新计算，可能小于 give）
        Map<BlockType, Integer> used = new EnumMap<>(BlockType.class);
        // drops：丢弃说明，形如 history:-3（整条丢弃）或 memory:truncated（尾部截断）
        Map<BlockType, String> drops = new EnumMap<>(BlockType.class);
        for (Map.Entry<BlockType, List<String>> entry : segments.entrySet()) {
            BlockType type = entry.getKey();
            SliceOutcome outcome = sliceSegments(type, entry.getValue(), give.getOrDefault(type, 0));
            if (!outcome.kept().isEmpty()) {
                kept.put(type, outcome.kept());
                used.put(type, outcome.usedTokens());
            }
            if (outcome.droppedSegments() > 0 || outcome.truncated()) {
                drops.put(type, outcome.describe());
            }
        }

        // totalUsed：本次实际占用；总预算减去它就是日志里的 slack
        int totalUsed = used.values().stream().mapToInt(Integer::intValue).sum();
        Allocation allocation = Allocation.success(scene, kept, used, drops,
                totalUsed, profile.totalTokens());
        log.info(allocation.logLine());
        return allocation;
    }

    /**
     * 合并同类型块，得到“本次真正参与分配的内容”。
     *
     * 同一类型只保留第一次出现：调用点重复传同一块属于调用错误，
     * 静默忽略比把同一份内容扣两次预算安全。空块在 ContextBlock 构造时已过滤。
     */
    private Map<BlockType, List<String>> merge(List<ContextBlock> blocks) {
        Map<BlockType, List<String>> merged = new EnumMap<>(BlockType.class);
        if (blocks == null) {
            return merged;
        }
        for (ContextBlock block : blocks) {
            if (block != null && !block.isEmpty()) {
                merged.putIfAbsent(block.type(), block.segments());
            }
        }
        return merged;
    }

    /**
     * 计算每块的 token 需求（cost），作为后续所有分配判断的基准。
     *
     * 只算一次并复用，避免各步骤重复估算导致数字对不上。
     */
    private Map<BlockType, Integer> measure(Map<BlockType, List<String>> segments) {
        Map<BlockType, Integer> cost = new EnumMap<>(BlockType.class);
        segments.forEach((type, list) -> cost.put(type, tokensOf(list)));
        return cost;
    }

    /**
     * 片段列表的 token 成本：正文估算 + 片段间分隔符开销。
     *
     * 分隔符也要算钱，否则片段越多、实际拼接越容易超出预算。
     */
    private int tokensOf(List<String> segments) {
        int tokens = 0;
        for (int i = 0; i < segments.size(); i++) {
            tokens += TokenEstimator.estimate(segments.get(i));
            if (i > 0) {
                tokens += SEGMENT_SEPARATOR_TOKENS;
            }
        }
        return tokens;
    }

    /**
     * 按固定顺序回收已发出的保底，直到缺口补齐。
     *
     * 只从低价值的块开始收，且每块最多收回“还欠的那部分”，不做整块清空：
     * 一旦补平立刻停止，避免回收过度后还要在步骤5 把额度重新分回去。
     * 因为步骤2 已保证剩余额度非负，把保底全部收回一定能把缺口补平，
     * 所以正常情况下返回值恒为 0。
     *
     * @param give    当前分配表，会被就地修改
     * @param deficit 负数，表示还差多少预算
     * @return 回收后的缺口；0 表示已补平
     */
    private int degrade(Map<BlockType, Integer> give, int deficit) {
        for (BlockType type : DEGRADE_ORDER) {
            if (deficit >= 0) {
                break;
            }
            // have：这块当前已经分到的额度；为 0 说明本来就没分到，跳过
            int have = give.getOrDefault(type, 0);
            if (have <= 0) {
                continue;
            }
            // cut：本次收回量。封顶在“还欠多少”，所以只补平缺口，不整块清空
            int cut = Math.min(have, -deficit);
            give.put(type, have - cut);
            // deficit：负数表示还欠多少，每次加上 cut 向 0 靠近
            deficit += cut;
        }
        return deficit;
    }

    /**
     * 能力：用剩余预算按权重给“还有缺口”的块补发额度，直到钱分完或所有人都装满。
     *
     * 这一步负责“富余时怎么分”：按权重比例分配，单块不超过自己的缺口，
     * 装满的块退出下一轮，未分完的额度重新分摊给还饿着的块。
     *
     * @param give        分配表，会被就地累加
     * @param cost        每块的内容需求，用于判断缺口
     * @param allocatable 所有非强制块
     * @param remaining   进入本步时的余额
     * @param profile     权重的来源
     * @return 分完后仍未花掉的余额，交给步骤6 或记为空闲额度
     *
     * 关键约束：
     * 1. 每轮用 pool 快照做基数，避免边分边缩小导致结果依赖遍历顺序；
     * 2. 单块最多拿到自己的缺口（demand），内容少的块不会虚占额度；
     * 3. 装满的块不进入下一轮，剩余额度自动由分母变小分摊给其他人；
     * 4. 一轮一分钱都没分出去时立即退出，防止整数除法在钱很少时死循环。
     */
    private int distributeByWeight(Map<BlockType, Integer> give, Map<BlockType, Integer> cost,
                                   List<BlockType> allocatable, int remaining,
                                   ContextProfile profile) {
        // hungry：还缺额度的块；每轮结束后只保留本轮没装满的
        List<BlockType> hungry = allocatable.stream()
                .filter(type -> cost.getOrDefault(type, 0) > give.getOrDefault(type, 0))
                .toList();
        while (remaining > 0 && !hungry.isEmpty()) {
            // pool：本轮分配基数。用快照而不是实时 remaining，避免结果依赖遍历顺序
            int pool = remaining;
            // totalWeight：本轮参与者的权重之和，作为份额计算的分母
            long totalWeight = hungry.stream()
                    .mapToLong(type -> Math.max(0, profile.weightOf(type)))
                    .sum();
            if (totalWeight <= 0) {
                break;
            }
            // distributed：本轮实际分出去的总额，用于扣减余额并检测“一分没分出”的死循环
            int distributed = 0;
            // nextRound：本轮没装满、需要进入下一轮继续分的块
            List<BlockType> nextRound = new ArrayList<>();
            for (BlockType type : hungry) {
                // demand：这块还差多少才装满
                int demand = cost.getOrDefault(type, 0) - give.getOrDefault(type, 0);
                // raw：按权重应得的份额
                long raw = pool * Math.max(0, profile.weightOf(type)) / totalWeight;
                // add：实际能拿到的额度，封顶在 demand，避免内容少的块虚占预算
                int add = (int) Math.min(raw, demand);
                give.merge(type, add, Integer::sum);
                distributed += add;
                if (demand - add > 0) {
                    nextRound.add(type);
                }
            }
            if (distributed <= 0) {
                break;
            }
            remaining -= distributed;
            hungry = nextRound;
        }
        return remaining;
    }

    /**
     * 把最后的零头交给弹性块（目前只有历史）。
     *
     * 不用权重：弹性块的语义是“给多少都能装下”，所以剩多少给多少，
     * 受自身内容大小封顶。多个弹性块按块类型顺序依次吃。
     */
    private int fillElastic(Map<BlockType, Integer> give, Map<BlockType, Integer> cost,
                            List<BlockType> allocatable, int remaining) {
        for (BlockType type : allocatable) {
            if (!type.elastic() || remaining <= 0) {
                continue;
            }
            // demand：这个弹性块还差多少才装满
            int demand = cost.getOrDefault(type, 0) - give.getOrDefault(type, 0);
            // add：剩余额度与自身缺口的较小值，避免超过内容大小
            int add = Math.min(remaining, Math.max(0, demand));
            give.merge(type, add, Integer::sum);
            remaining -= add;
        }
        return remaining;
    }

    /**
     * 按最终额度裁剪一个块的内容。
     *
     * 方向由块类型决定：头部型（检索/证据/工具/摘要）保留前缀，尾部型（历史）保留后缀。
     * 前面六步算出的 give 在这里才真正落到文本上。
     */
    private SliceOutcome sliceSegments(BlockType type, List<String> segments, int budgetTokens) {
        return type.keepTail()
                ? sliceFromTail(segments, budgetTokens)
                : sliceFromHead(segments, budgetTokens);
    }

    /**
     * 从头部保留：适用于按重要度降序传入的块（检索、证据、工具、摘要）。
     *
     * 整条装得下就整条留；遇到第一条装不下的，切出能放下的部分后立即停止，
     * 后面的片段全部丢弃——碎片信息价值低，还占预算。
     */
    private SliceOutcome sliceFromHead(List<String> segments, int budgetTokens) {
        List<String> kept = new ArrayList<>();
        int used = 0;
        boolean truncated = false;
        int consumed = 0;
        for (int i = 0; i < segments.size(); i++) {
            String segment = segments.get(i);
            int separator = kept.isEmpty() ? 0 : SEGMENT_SEPARATOR_TOKENS;
            int segmentCost = TokenEstimator.estimate(segment);
            if (used + separator + segmentCost <= budgetTokens) {
                kept.add(segment);
                used += separator + segmentCost;
                consumed = i + 1;
                continue;
            }
            // 当前片装不下：尝试切片保住一部分，剩余片段整体丢弃
            int left = budgetTokens - used - separator;
            String sliced = TextSlicer.sliceToTokens(segment, left);
            if (!sliced.isBlank()) {
                kept.add(sliced);
                used += separator + TokenEstimator.estimate(sliced);
                truncated = true;
                consumed = i + 1;
            }
            break;
        }
        return new SliceOutcome(kept, used, segments.size() - consumed, truncated);
    }

    /**
     * 从尾部保留：适用于按时间正序传入的历史。
     *
     * 从最新一条往回装，装不下就丢弃更旧的整条消息；
     * 只有“最新一条”允许切成尾部片段，因为它是唯一还可能有用的上下文。
     */
    private SliceOutcome sliceFromTail(List<String> segments, int budgetTokens) {
        Deque<String> kept = new ArrayDeque<>();
        int used = 0;
        boolean truncated = false;
        int consumed = 0;
        for (int i = segments.size() - 1; i >= 0; i--) {
            String segment = segments.get(i);
            int separator = kept.isEmpty() ? 0 : SEGMENT_SEPARATOR_TOKENS;
            int segmentCost = TokenEstimator.estimate(segment);
            if (used + separator + segmentCost <= budgetTokens) {
                kept.addFirst(segment);
                used += separator + segmentCost;
                consumed++;
                continue;
            }
            // 最新一条都装不下时保留它的结尾，避免整段历史直接丢失；
            // 更早的消息不做切片，半条旧对话价值低，直接整条丢弃。
            if (kept.isEmpty()) {
                String sliced = tailOf(segment, budgetTokens);
                if (!sliced.isBlank()) {
                    kept.addFirst(sliced);
                    used += TokenEstimator.estimate(sliced);
                    truncated = true;
                    consumed++;
                }
            }
            break;
        }
        return new SliceOutcome(new ArrayList<>(kept), used, segments.size() - consumed, truncated);
    }

    /**
     * 从文本尾部按 token 预算截取。
     *
     * 历史的最新一条装不下时用这个：保留结尾（最近说的话），丢掉开头。
     * 用二分查长度，因为 token 估算不是线性的；maxTokens<=0 返回空串。
     */
    private String tailOf(String text, int maxTokens) {
        if (text == null || text.isEmpty() || maxTokens <= 0) {
            return "";
        }
        if (TokenEstimator.estimate(text) <= maxTokens) {
            return text;
        }
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (TokenEstimator.estimate(text.substring(text.length() - mid)) <= maxTokens) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low <= 0 ? "" : text.substring(text.length() - low).stripLeading();
    }

    /** 从配置构建场景档位表。 */
    private static Map<ContextScene, ContextProfile> buildProfiles(AgentProperties.Context context) {
        Map<ContextScene, ContextProfile> result = new EnumMap<>(ContextScene.class);
        if (context == null || context.getScenes() == null) {
            return result;
        }
        context.getScenes().forEach((scene, config) -> {
            if (scene == null || config == null) {
                return;
            }
            int total = config.getTotalTokens() > 0
                    ? config.getTotalTokens() : context.getDefaultTotalTokens();
            result.put(scene, new ContextProfile(total, config.getWeights(), config.getMinimums()));
        });
        return result;
    }

    /** 构建未单独配置场景使用的默认档。 */
    private static ContextProfile buildFallback(AgentProperties.Context context) {
        int total = context == null ? 8000 : context.getDefaultTotalTokens();
        return ContextProfile.of(total);
    }

    /** 单个块的裁剪结果，供丢弃统计和日志使用。 */
    private record SliceOutcome(List<String> kept, int usedTokens,
                                int droppedSegments, boolean truncated) {

        /** 生成可读的丢弃说明：整条丢弃记 "-N"，尾部截断记 "truncated"。 */
        String describe() {
            if (droppedSegments > 0 && truncated) {
                return "truncated+" + droppedSegments;
            }
            if (truncated) {
                return "truncated";
            }
            return "-" + droppedSegments;
        }
    }
}
