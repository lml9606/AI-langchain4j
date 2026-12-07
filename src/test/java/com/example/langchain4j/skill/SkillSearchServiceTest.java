package com.example.langchain4j.skill;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Skill 候选检索测评：相似技能按问题描述优先排序。 */
class SkillSearchServiceTest {

    /** 商户额度问题应排在普通知识问答技能之前。 */
    @Test
    void ranksMatchingSkillFirst() {
        SkillRuntime diagnosis = runtime(1L, "merchant_quota_usage_diagnosis",
                "商户额度未使用诊断",
                "查询商户本月报名、额度和交易使用情况");
        SkillRuntime knowledge = runtime(2L, "policy_qa", "制度知识问答",
                "回答制度政策相关的问题");

        List<SkillRuntime> result = new SkillSearchService().rank(
                "查一下商户为什么没有使用额度", List.of(knowledge, diagnosis), 1);

        assertThat(result).extracting(SkillRuntime::skillCode)
                .containsExactly("merchant_quota_usage_diagnosis");
    }

    /** 构造最小运行时 Skill。 */
    private SkillRuntime runtime(long id, String code, String name, String description) {
        SkillManifest manifest = new SkillManifest(description, List.of(),
                List.of("SUPPORT"), List.of("tool"), "instruction");
        return new SkillRuntime(id, code, name, id + 100, 1,
                SkillWorkflowType.MERCHANT_QUOTA_DIAGNOSIS, manifest,
                "checksum", "SYSTEM", "BUSINESS", null, null);
    }
}
