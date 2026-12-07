package com.example.langchain4j.skill;

import com.example.langchain4j.agent.AgentService;
import com.example.langchain4j.agent.dto.ChatRequest;
import com.example.langchain4j.agent.dto.ChatResponse;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.business.enrollment.EnrollmentRequest;
import com.example.langchain4j.business.enrollment.EnrollmentService;
import com.example.langchain4j.business.merchant.MerchantRequest;
import com.example.langchain4j.business.merchant.MerchantService;
import com.example.langchain4j.business.merchant.SupportMerchantAccessRequest;
import com.example.langchain4j.business.quota.QuotaRequest;
import com.example.langchain4j.business.quota.QuotaService;
import com.example.langchain4j.llm.LlmGateway;
import com.example.langchain4j.llm.model.LlmRequest;
import com.example.langchain4j.llm.model.LlmResult;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Skill 真实数据库纵向闭环：客服授权商户、自动路由、固定只读诊断、回答和审计。
 *
 * 模型网关在测试中替换为确定性响应，数据库、Redis、图、会话、商户授权和审计均使用真实实现。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "agent.memory.enabled=false",
        "agent.skill.enabled=true",
        "agent.skill.cache-ttl-seconds=1"
})
class SkillGraphIntegrationTest {

    @Autowired
    private AgentService agentService;
    @Autowired
    private MerchantService merchantService;
    @Autowired
    private EnrollmentService enrollmentService;
    @Autowired
    private QuotaService quotaService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @MockitoBean
    private LlmGateway llmGateway;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private final String adminUser = "it_admin_" + suffix;
    private final String supportUser = "it_support_" + suffix;
    private final String ownerUser = "it_owner_" + suffix;
    private final String merchantNo = "IT" + suffix.toUpperCase();

    /** 执行完成后清理本用例创建的用户、商户、业务行和会话。 */
    @AfterEach
    void cleanup() {
        UserContext.clear();
        jdbcTemplate.update("""
                DELETE FROM ai_message
                WHERE conversation_id IN (
                    SELECT conversation_id FROM ai_conversation
                    WHERE user_id IN (?, ?, ?))
                """, adminUser, supportUser, ownerUser);
        jdbcTemplate.update("""
                DELETE FROM ai_conversation_summary
                WHERE conversation_id IN (
                    SELECT conversation_id FROM ai_conversation
                    WHERE user_id IN (?, ?, ?))
                """, adminUser, supportUser, ownerUser);
        jdbcTemplate.update("DELETE FROM ai_conversation WHERE user_id IN (?, ?, ?)",
                adminUser, supportUser, ownerUser);
        jdbcTemplate.update("DELETE FROM ai_merchant_diagnosis_audit WHERE operator_user_id IN (?, ?)",
                adminUser, supportUser);
        jdbcTemplate.update("DELETE FROM quota WHERE user_id = ?", ownerUser);
        jdbcTemplate.update("DELETE FROM enrollment WHERE user_id = ?", ownerUser);
        jdbcTemplate.update("DELETE FROM ai_support_merchant_scope WHERE support_user_id = ?",
                supportUser);
        jdbcTemplate.update("DELETE FROM ai_merchant WHERE merchant_no = ?", merchantNo);
        jdbcTemplate.update("DELETE FROM ai_user WHERE username IN (?, ?, ?)",
                adminUser, supportUser, ownerUser);
    }

    /**
     * 客服提出“商户本月为什么没使用额度”时，系统自动选择 Skill，
     * 以商户 ownerUserId 查询真实报名和额度，并返回可引用证据。
     */
    @Test
    void supportDiagnosesAuthorizedMerchantThroughPublishedSkill() {
        seedUsers();
        merchantService.create(new MerchantRequest(
                merchantNo, "集成测试商户", ownerUser, "ACTIVE"), adminUser);
        merchantService.updateSupportAccess(merchantNo,
                new SupportMerchantAccessRequest(supportUser, true), adminUser);
        String enrollmentNo = enrollmentService.create(ownerUser, new EnrollmentRequest(
                "集成测试商户", "13800001234", new BigDecimal("500"), "skill-it")).getEnrollmentNo();
        String month = YearMonth.now(ZoneId.of("Asia/Shanghai")).toString();
        quotaService.create(ownerUser, new QuotaRequest(
                enrollmentNo, "ACT" + suffix, month, "DEFAULT",
                new BigDecimal("1000"), BigDecimal.ZERO));
        stubLlm(month);

        UserContext.set(supportUser, "SUPPORT");
        ChatRequest request = new ChatRequest();
        request.setQuery("帮我查一下" + merchantNo + "这个月报名了为什么没使用额度");
        ChatResponse response = agentService.chat(request);

        assertThat(response.isFallback()).isFalse();
        assertThat(response.getResult()).contains("诊断完成");
        assertThat(response.getSkillCode()).isEqualTo("merchant_quota_usage_diagnosis");
        assertThat(response.getSkillVersion()).isEqualTo(1);
        assertThat(response.getBusinessData()).anyMatch(row ->
                "MERCHANT".equals(row.get("recordType")));
        assertThat(response.getBusinessData()).anyMatch(row ->
                "ENROLLMENT".equals(row.get("recordType")));
        assertThat(response.getBusinessData()).anyMatch(row ->
                "QUOTA".equals(row.get("recordType")));
        assertThat(response.getCitations()).isNotEmpty();
    }

    /** 写入测试用户；密码哈希只需占位，因为测试不登录。 */
    private void seedUsers() {
        insertUser(adminUser, "ADMIN");
        insertUser(supportUser, "SUPPORT");
        insertUser(ownerUser, "USER");
    }

    /** 使用唯一用户名写入最小用户记录。 */
    private void insertUser(String username, String role) {
        jdbcTemplate.update("INSERT INTO ai_user(username, password_hash, role) VALUES (?, ?, ?)",
                username, "$2a$10$abcdefghijklmnopqrstuv", role);
    }

    /** 为图内各结构化节点返回确定性 JSON，回答节点返回固定自然语言。 */
    private void stubLlm(String month) {
        when(llmGateway.generateJson(any(LlmRequest.class))).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            String json = switch (request.scene()) {
                case "intent-plan" -> """
                        {"intent":"task",
                         "primaryQuery":"查询商户本月报名和额度使用",
                         "subQueries":["查询商户本月报名和额度使用"],
                         "complexity":"simple","risk":"medium","reason":"客服商户诊断"}
                        """;
                case "skill-route" -> """
                        {"skillCode":"merchant_quota_usage_diagnosis",
                         "reason":"请求同时涉及商户、报名和额度诊断"}
                        """;
                case "merchant-diagnosis-resolve" ->
                        "{\"merchantNo\":\"" + merchantNo + "\",\"month\":\"" + month + "\","
                                + "\"reason\":\"用户明确给出商户和本月\"}";
                case "memory-extract" -> "{\"memories\":[]}";
                default -> "{}";
            };
            return com.example.langchain4j.common.util.JsonUtil.fromJson(
                    json, com.fasterxml.jackson.databind.JsonNode.class);
        });
        when(llmGateway.generate(any(LlmRequest.class))).thenReturn(
                LlmResult.of("诊断完成：已报名、已分配额度、本月尚未使用额度。",
                        20, FinishReason.STOP));
    }
}
