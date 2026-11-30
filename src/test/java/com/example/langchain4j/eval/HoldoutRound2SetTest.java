package com.example.langchain4j.eval;

import com.example.langchain4j.common.util.JsonUtil;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 第二轮 Holdout 完整性测试：校验规模、覆盖、关键词数量和与历史集合的不重复性。 */
class HoldoutRound2SetTest {

    private static final String ROUND2_RESOURCE = "eval/golden-holdout-round2.jsonl";
    private static final List<String> PRIOR_RESOURCES = List.of(
            "eval/golden-retrieval.jsonl",
            "eval/golden-holdout.jsonl");

    /** 第二轮固定为 20 条，字段合法且 ID、query 唯一，避免临时增删导致样本漂移。 */
    @Test
    void round2SetIsWellFormedAndStable() throws IOException {
        List<EvalCase> cases = loadCases(ROUND2_RESOURCE);

        assertThat(cases).hasSize(20);
        EvalCase.validate(cases);
        assertThat(cases).extracting(EvalCase::id).doesNotHaveDuplicates();
        assertThat(cases).extracting(EvalCase::query).doesNotHaveDuplicates();
    }

    /** 至少覆盖 6 个分类，防止题目集中到单一知识域。 */
    @Test
    void round2CoversMultipleCategories() throws IOException {
        List<EvalCase> cases = loadCases(ROUND2_RESOURCE);

        assertThat(cases.stream().map(EvalCase::category).distinct().count())
                .isGreaterThanOrEqualTo(6);
    }

    /** 每题的期望关键词保持 2~4 个，避免过宽评测掩盖真实漏召回。 */
    @Test
    void eachCaseHasFocusedExpectedKeywords() throws IOException {
        assertThat(loadCases(ROUND2_RESOURCE))
                .allSatisfy(evalCase -> assertThat(evalCase.expectedKeywords())
                        .hasSizeBetween(2, 4));
    }

    /** 第二轮 query 不能复用回归集或第一轮 holdout，否则不再是独立验证集。 */
    @Test
    void round2DoesNotReusePriorQueries() throws IOException {
        Set<String> prior = new HashSet<>();
        for (String resource : PRIOR_RESOURCES) {
            for (EvalCase evalCase : loadCases(resource)) {
                prior.add(normalize(evalCase.query()));
            }
        }

        assertThat(loadCases(ROUND2_RESOURCE))
                .extracting(c -> normalize(c.query()))
                .doesNotContainAnyElementsOf(prior);
    }

    /** 读取 JSONL 测评集；空行和注释跳过，解析错误附带行号。 */
    private List<EvalCase> loadCases(String resource) throws IOException {
        InputStream input = Objects.requireNonNull(
                getClass().getClassLoader().getResourceAsStream(resource),
                "缺少测评资源: " + resource);
        List<EvalCase> cases = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank() || line.trim().startsWith("#")) {
                    continue;
                }
                try {
                    cases.add(JsonUtil.fromJson(line, EvalCase.class));
                } catch (RuntimeException e) {
                    throw new IllegalStateException(
                            resource + " 第 " + lineNo + " 行解析失败", e);
                }
            }
        }
        return cases;
    }

    /** 比较 query 前统一去空白和小写，避免仅空格或大小写不同造成假重复。 */
    private String normalize(String query) {
        return query == null ? "" : query.replaceAll("\\s+", "")
                .toLowerCase(Locale.ROOT);
    }
}
