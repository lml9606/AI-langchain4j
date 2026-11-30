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
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Holdout 测评集完整性测试：验证新题规模、覆盖和与回归集不重叠。 */
class HoldoutRetrievalSetTest {

    private static final String HOLDOUT_RESOURCE = "eval/golden-holdout.jsonl";
    private static final String REGRESSION_RESOURCE = "eval/golden-retrieval.jsonl";

    /** Holdout 保持 12~15 条，字段完整且 ID、query 唯一。 */
    @Test
    void holdoutSetIsSmallAndWellFormed() throws IOException {
        List<EvalCase> cases = loadCases(HOLDOUT_RESOURCE);

        assertThat(cases).hasSizeBetween(12, 15);
        assertThat(cases).extracting(EvalCase::id).doesNotHaveDuplicates();
        assertThat(cases).extracting(EvalCase::query).doesNotHaveDuplicates();
        EvalCase.validate(cases);
    }

    /** Holdout 至少覆盖 6 个分类，避免验收样本集中到单一主题。 */
    @Test
    void holdoutCoversMultipleCategories() throws IOException {
        List<EvalCase> cases = loadCases(HOLDOUT_RESOURCE);

        assertThat(cases.stream().map(EvalCase::category).distinct().count())
                .isGreaterThanOrEqualTo(6);
    }

    /** Holdout 的 query 不能与已经参与调参的回归集重复。 */
    @Test
    void holdoutDoesNotReuseRegressionQueries() throws IOException {
        Set<String> regressionQueries = new HashSet<>();
        for (EvalCase evalCase : loadCases(REGRESSION_RESOURCE)) {
            regressionQueries.add(normalize(evalCase.query()));
        }

        assertThat(loadCases(HOLDOUT_RESOURCE))
                .extracting(c -> normalize(c.query()))
                .doesNotContainAnyElementsOf(regressionQueries);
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
        return query == null ? "" : query.replaceAll("\\s+", "").toLowerCase();
    }
}
