package com.example.langchain4j.business.merchant;

import com.example.langchain4j.business.enrollment.Enrollment;
import com.example.langchain4j.business.enrollment.EnrollmentService;
import com.example.langchain4j.business.quota.Quota;
import com.example.langchain4j.business.quota.QuotaService;
import com.example.langchain4j.business.transaction.QuotaTransaction;
import com.example.langchain4j.business.transaction.QuotaTransactionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 商户额度未使用诊断规则测评。 */
@ExtendWith(MockitoExtension.class)
class MerchantQuotaDiagnosisServiceTest {

    @Mock
    private MerchantService merchantService;
    @Mock
    private EnrollmentService enrollmentService;
    @Mock
    private QuotaService quotaService;
    @Mock
    private QuotaTransactionService transactionService;
    @Mock
    private MerchantDiagnosisAuditMapper auditMapper;

    private MerchantQuotaDiagnosisService service;
    private Merchant merchant;

    /** 构造已授权商户和诊断服务。 */
    @BeforeEach
    void setUp() {
        service = new MerchantQuotaDiagnosisService(merchantService, enrollmentService,
                quotaService, transactionService, auditMapper);
        merchant = new Merchant();
        merchant.setId(1L);
        merchant.setMerchantNo("M001");
        merchant.setMerchantName("测试商户");
        merchant.setOwnerUserId("merchant-user");
        merchant.setStatus("ACTIVE");
        when(merchantService.requireAuthorizedMerchant("M001", "admin", "ADMIN"))
                .thenReturn(merchant);
    }

    /** 无报名时明确输出 NO_ENROLLMENT。 */
    @Test
    void noEnrollmentIsClassified() {
        when(enrollmentService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of());
        when(quotaService.list("merchant-user", null, null, "2026-12", 100))
                .thenReturn(List.of());
        when(transactionService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of());

        MerchantQuotaDiagnosisResult result = diagnose();

        assertThat(result.outcomeCode()).isEqualTo("NO_ENROLLMENT");
        assertThat(result.summary()).contains("没有查询到报名记录");
        verify(auditMapper).insert(any(MerchantDiagnosisAudit.class));
    }

    /** 有报名无额度时明确输出 NO_QUOTA。 */
    @Test
    void enrollmentWithoutQuotaIsClassified() {
        when(enrollmentService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of(enrollment()));
        when(quotaService.list("merchant-user", null, null, "2026-12", 100))
                .thenReturn(List.of());
        when(transactionService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of());

        MerchantQuotaDiagnosisResult result = diagnose();

        assertThat(result.outcomeCode()).isEqualTo("NO_QUOTA");
        assertThat(result.businessData()).anyMatch(row ->
                "ENROLLMENT".equals(row.get("recordType")));
    }

    /** 有报名和额度但无交易、无已用金额时输出 QUOTA_UNUSED。 */
    @Test
    void unusedQuotaIsClassified() {
        when(enrollmentService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of(enrollment()));
        when(quotaService.list("merchant-user", null, null, "2026-12", 100))
                .thenReturn(List.of(quota(BigDecimal.ZERO)));
        when(transactionService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of());

        MerchantQuotaDiagnosisResult result = diagnose();

        assertThat(result.outcomeCode()).isEqualTo("QUOTA_UNUSED");
        assertThat(result.summary()).contains("没有交易流水");
    }

    /** 已用金额大于零但无流水时标记台账不一致，避免误报“已使用”。 */
    @Test
    void usedAmountWithoutTransactionIsLedgerMismatch() {
        when(enrollmentService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of(enrollment()));
        when(quotaService.list("merchant-user", null, null, "2026-12", 100))
                .thenReturn(List.of(quota(new BigDecimal("100"))));
        when(transactionService.listByMonth("merchant-user", "2026-12", 100))
                .thenReturn(List.of());

        MerchantQuotaDiagnosisResult result = diagnose();

        assertThat(result.outcomeCode()).isEqualTo("LEDGER_MISMATCH");
    }

    /** 统一调用诊断入口，固定操作员与 Skill 元数据。 */
    private MerchantQuotaDiagnosisResult diagnose() {
        return service.diagnose("admin", "ADMIN", "conv-1", "req-1",
                "merchant_quota_usage_diagnosis", 1, "M001", "2026-12");
    }

    /** 构造最小报名记录。 */
    private Enrollment enrollment() {
        Enrollment enrollment = new Enrollment();
        enrollment.setId(10L);
        enrollment.setEnrollmentNo("EN001");
        enrollment.setApplicantName("张三");
        enrollment.setPhone("13800001234");
        enrollment.setAmount(new BigDecimal("500"));
        return enrollment;
    }

    /** 构造最小额度记录。 */
    private Quota quota(BigDecimal used) {
        Quota quota = new Quota();
        quota.setId(20L);
        quota.setActivityNo("A001");
        quota.setEnrollmentNo("EN001");
        quota.setMonth("2026-12");
        quota.setTotalAmount(new BigDecimal("1000"));
        quota.setUsedAmount(used);
        return quota;
    }
}
