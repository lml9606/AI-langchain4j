package com.example.langchain4j.skill;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Skill 候选轻量检索：在权限硬过滤之后，按名称、路由说明和示例做词面重排。
 *
 * 当前项目 Skill 数量有限，先用确定性的字符二元组覆盖中英文；
 * 后续数量增大时可在不改路由协议的前提下替换为 pgvector 召回。
 */
@Component
public class SkillSearchService {

    /**
     * 能力：按用户问题对已过滤候选排序并截断 Top K。
     *
     * @param query 用户有效查询
     * @param candidates 已通过空间、授权、角色和安装校验的候选
     * @param topK 最大返回条数
     * @return 按相关度降序的候选；同分保持原目录顺序
     */
    public List<SkillRuntime> rank(String query, List<SkillRuntime> candidates, int topK) {
        int limit = Math.max(1, topK);
        Set<String> queryTerms = terms(query);
        List<Scored> scored = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            SkillRuntime skill = candidates.get(i);
            Set<String> skillTerms = terms(skill.name() + " "
                    + skill.manifest().routingDescription() + " "
                    + String.join(" ", skill.manifest().examples()));
            long overlap = queryTerms.stream().filter(skillTerms::contains).count();
            double score = queryTerms.isEmpty() ? 0.0 : (double) overlap / queryTerms.size();
            if (skillTerms.contains(query == null ? "" : query.trim().toLowerCase(Locale.ROOT))) {
                score += 1.0;
            }
            scored.add(new Scored(skill, score, i));
        }
        return scored.stream()
                .sorted(Comparator.comparingDouble(Scored::score).reversed()
                        .thenComparingInt(Scored::index))
                .limit(limit)
                .map(Scored::skill)
                .toList();
    }

    /**
     * 生成中英文检索词：连续字母数字视为词，中文使用相邻字符二元组。
     */
    private Set<String> terms(String text) {
        String normalized = text == null ? "" : text.toLowerCase(Locale.ROOT).trim();
        Set<String> result = new LinkedHashSet<>();
        StringBuilder token = new StringBuilder();
        List<String> han = new ArrayList<>();
        for (int i = 0; i < normalized.length(); i++) {
            char current = normalized.charAt(i);
            if (Character.isLetterOrDigit(current)) {
                token.append(current);
                if (isHan(current)) {
                    han.add(String.valueOf(current));
                }
            } else if (!token.isEmpty()) {
                result.add(token.toString());
                token.setLength(0);
            }
        }
        if (!token.isEmpty()) {
            result.add(token.toString());
        }
        for (int i = 0; i + 1 < han.size(); i++) {
            result.add(han.get(i) + han.get(i + 1));
        }
        return result;
    }

    /** 判断字符是否属于汉字区间。 */
    private boolean isHan(char value) {
        return Character.UnicodeScript.of(value) == Character.UnicodeScript.HAN;
    }

    /** 排序内部项：保留原目录索引用于稳定排序。 */
    private record Scored(SkillRuntime skill, double score, int index) {
    }
}
