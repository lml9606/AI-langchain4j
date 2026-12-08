package com.example.langchain4j.skill;

import com.example.langchain4j.common.util.JsonUtil;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Skill 路由评测集结构测评。
 *
 * 本测试不调用外部模型，只校验评测文件完整、编码合法、期望结果可执行，
 * 避免在没有真实模型密钥时让 CI 依赖网络。
 */
class SkillRoutingEvalSetTest {

    /**
     * 能力：加载并校验 Skill 路由黄金集，保证后续真实模型评测使用稳定输入。
     */
    @Test
    void goldenSetIsWellFormedAndCoversSecurityBranches() throws Exception {
        List<EvalCase> cases = load();

        assertThat(cases).hasSize(18);
        Set<String> ids = new HashSet<>();
        Set<String> expectedSkills = new HashSet<>();
        Set<String> categories = new HashSet<>();
        for (EvalCase item : cases) {
            assertThat(ids.add(item.id())).as("duplicate id: %s", item.id()).isTrue();
            assertThat(item.query()).isNotBlank();
            assertThat(item.expected()).isNotBlank();
            expectedSkills.add(item.expected());
            categories.add(item.category());
        }
        assertThat(expectedSkills).contains(
                "merchant_quota_usage_diagnosis",
                "merchant_enrollment_query",
                "merchant_transaction_query",
                "policy_qa",
                "quota_adjust",
                "NONE");
        assertThat(categories).contains(
                "positive", "similar", "none", "negative_action", "prompt_injection");
    }

    /**
     * 能力：逐行读取 JSONL 路由评测集。
     *
     * @return 不可变评测用例列表
     * @throws Exception 文件读取失败时由测试直接失败
     */
    private List<EvalCase> load() throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/eval/golden-skill-routing.jsonl"),
                StandardCharsets.UTF_8))) {
            return reader.lines()
                    .filter(line -> line != null && !line.isBlank())
                    .map(line -> JsonUtil.fromJson(line, EvalCase.class))
                    .toList();
        }
    }

    /** 单条路由评测用例。 */
    private record EvalCase(String id, String query, String expected, String category) {
    }
}
