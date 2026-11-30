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

/** 第三轮最终独立 Holdout 完整性测试：检查规模、分类、关键词数量和历史集合隔离。 */
class HoldoutRound3SetTest {

    private static final String ROUND3_RESOURCE = "eval/golden-holdout-round3.jsonl";
    private static final List<String> PRIOR_RESOURCES = List.of(
            "eval/golden-retrieval.jsonl",
            "eval/golden-holdout.jsonl",
            "eval/golden-holdout-round2.jsonl");

    /** 最终验证集固定 20 条，字段合法且 ID、query 唯一。 */
    @Test
    void round3SetIsWellFormedAndStable() throws IOException {
        List<EvalCase> cases = loadCases(ROUND3_RESOURCE);

        assertThat(cases).hasSize(20);
        EvalCase.validate(cases);
        assertThat(cases).extracting(EvalCase::id).doesNotHaveDuplicates();
        assertThat(cases).extracting(EvalCase::query).doesNotHaveDuplicates();
    }

    /** 覆盖至少 6 个分类，避免最终验证退化成单领域考试。 */
    @Test
    void round3CoversMultipleCategories() throws IOException {
        List<EvalCase> cases = loadCases(ROUND3_RESOURCE);

        assertThat(cases.stream().map(EvalCase::category).distinct().count())
                .isGreaterThanOrEqualTo(6);
    }

    /** 每题只保留 2~4 个可核验关键词，减少宽泛匹配造成的假通过。 */
    @Test
    void eachCaseHasFocusedExpectedKeywords() throws IOException {
        assertThat(loadCases(ROUND3_RESOURCE))
                .allSatisfy(evalCase -> assertThat(evalCase.expectedKeywords())
                        .hasSizeBetween(2, 4));
    }

    /** 最终 set 不能复用此前任何集合的 query，否则不构成独立验证。 */
    @Test
    void round3DoesNotReusePriorQueries() throws IOException {
        Set<String> prior = new HashSet<>();
        for (String resource : PRIOR_RESOURCES) {
            for (EvalCase evalCase : loadCases(resource)) {
                prior.add(normalize(evalCase.query()));
            }
        }

        assertThat(loadCases(ROUND3_RESOURCE))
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
