package com.example.langchain4j.common.context;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 一次预算分配的结果。
 *
 * 调用点按类型取回已经裁剪好的内容即可，不再自己算字符数；
 * logLine 提供统一的一行观测，能看出每块用了多少、丢了什么、还剩多少额度。
 *
 * @param scene       调用场景
 * @param segments    每块保留下来的片段（已裁剪）
 * @param usedTokens  每块实际占用的 token（含片段间分隔符）
 * @param dropReasons 每块的丢弃说明；没有被丢弃的块不出现
 * @param totalUsed   全部分块实际占用
 * @param totalBudget 本次总预算
 */
public record Allocation(ContextScene scene,
                         Map<BlockType, List<String>> segments,
                         Map<BlockType, Integer> usedTokens,
                         Map<BlockType, String> dropReasons,
                         int totalUsed,
                         int totalBudget,
                         boolean success,
                         String errorCode,
                         String errorMessage) {

    /** 强制块本身就超出预算时的稳定错误码，供调用方做分支判断和日志检索。 */
    public static final String ERROR_CONTEXT_TOO_LONG = "CONTEXT_TOO_LONG";

    /** 归一化：所有映射做不可变拷贝，保证分配结果输出后不被调用方改写。 */
    public Allocation {
        segments = immutableSegments(segments);
        usedTokens = immutableTokens(usedTokens);
        dropReasons = immutableReasons(dropReasons);
        errorCode = errorCode == null ? "" : errorCode;
        errorMessage = errorMessage == null ? "" : errorMessage;
    }

    /** 构造成功的分配结果。 */
    public static Allocation success(ContextScene scene,
                                     Map<BlockType, List<String>> segments,
                                     Map<BlockType, Integer> usedTokens,
                                     Map<BlockType, String> dropReasons,
                                     int totalUsed, int totalBudget) {
        return new Allocation(scene, segments, usedTokens, dropReasons,
                totalUsed, totalBudget, true, "", "");
    }

    /**
     * 构造分配失败结果：强制块需求超过总预算，没有任何裁减空间。
     *
     * 用返回失败而不是抛异常，和项目里 ToolResult 的失败语义保持一致；
     * 调用方必须判断 failed() 并决定降级方式，不能继续用空内容调模型。
     *
     * @param scene          调用场景
     * @param totalBudget    本次预算
     * @param requiredTokens 强制块实际需要的 token
     */
    public static Allocation failure(ContextScene scene, int totalBudget, int requiredTokens) {
        return new Allocation(scene, Map.of(), Map.of(), Map.of(), 0, totalBudget, false,
                ERROR_CONTEXT_TOO_LONG,
                "输入内容过长：需要 " + requiredTokens + " token，预算 " + totalBudget + " token");
    }

    /** 分配是否失败；调用方在使用 content()/segments() 之前必须判断。 */
    public boolean failed() {
        return !success;
    }

    /** 取某块的完整文本；块不存在返回空串（调用方可以直接拼接，无需判空）。 */
    public String content(BlockType type) {
        return String.join("\n\n", segments.getOrDefault(type, List.of()));
    }

    /** 取某块的片段列表；历史消息这类需要逐条渲染的场景用这个。 */
    public List<String> segments(BlockType type) {
        return segments.getOrDefault(type, List.of());
    }

    /** 某块是否被分配了内容。 */
    public boolean has(BlockType type) {
        return !segments.getOrDefault(type, List.of()).isEmpty();
    }

    /** 剩余未使用额度，用于判断配置偏松还是偏紧。 */
    public int slack() {
        return Math.max(0, totalBudget - totalUsed);
    }

    /**
     * 生成一行结构化日志。
     *
     * 字段固定为 scene / total / slack / 各块用量 / dropped，
     * 便于用日志检索直接观察预算是否被某一块长期吃满。
     */
    public String logLine() {
        if (!success) {
            return "[context] scene=" + scene + " failed code=" + errorCode + " " + errorMessage;
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append("[context] scene=").append(scene)
                .append(" total=").append(totalUsed).append('/').append(totalBudget)
                .append(" slack=").append(slack());
        for (BlockType type : BlockType.values()) {
            Integer used = usedTokens.get(type);
            if (used == null) {
                continue;
            }
            sb.append(' ').append(type.name().toLowerCase()).append('=').append(used);
            if (type == BlockType.HISTORY) {
                sb.append('(').append(segments.getOrDefault(type, List.of()).size()).append("条)");
            }
        }
        sb.append(" dropped=");
        if (dropReasons.isEmpty()) {
            sb.append("none");
        } else {
            sb.append(dropReasons.entrySet().stream()
                    .map(entry -> entry.getKey().name().toLowerCase() + ":" + entry.getValue())
                    .collect(Collectors.joining(",")));
        }
        return sb.toString();
    }

    /** 片段映射的不可变拷贝；空值统一转空列表。 */
    private static Map<BlockType, List<String>> immutableSegments(Map<BlockType, List<String>> source) {
        Map<BlockType, List<String>> copy = new EnumMap<>(BlockType.class);
        if (source != null) {
            source.forEach((type, value) -> {
                if (type != null) {
                    copy.put(type, value == null ? List.of() : List.copyOf(value));
                }
            });
        }
        return Collections.unmodifiableMap(copy);
    }

    /** token 用量映射的不可变拷贝。 */
    private static Map<BlockType, Integer> immutableTokens(Map<BlockType, Integer> source) {
        Map<BlockType, Integer> copy = new EnumMap<>(BlockType.class);
        if (source != null) {
            copy.putAll(source);
        }
        return Collections.unmodifiableMap(copy);
    }

    /** 丢弃说明映射的不可变拷贝。 */
    private static Map<BlockType, String> immutableReasons(Map<BlockType, String> source) {
        Map<BlockType, String> copy = new EnumMap<>(BlockType.class);
        if (source != null) {
            copy.putAll(source);
        }
        return Collections.unmodifiableMap(copy);
    }
}
