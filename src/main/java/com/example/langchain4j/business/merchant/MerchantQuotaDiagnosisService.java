package com.example.langchain4j.business.merchant;

import com.example.langchain4j.business.enrollment.Enrollment;
import com.example.langchain4j.business.enrollment.EnrollmentService;
import com.example.langchain4j.business.quota.Quota;
import com.example.langchain4j.business.quota.QuotaService;
import com.example.langchain4j.business.transaction.QuotaTransaction;
import com.example.langchain4j.business.transaction.QuotaTransactionService;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.skill.SkillConstants;
import com.example.langchain4j.tool.api.model.ToolEvidence;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商户额度未使用诊断服务。
 *
 * 先用商户主数据确认操作员越权边界，再以商户 ownerUserId 查询报名、额度和交易。
 * 本服务只读，不修改任何业务表；每次查询无论成功失败都写跨商户审计。
 */
@Slf4j
@Service
public class MerchantQuotaDiagnosisService {

    private static final int QUERY_LIMIT = 100;
    private final MerchantService merchantService;
    private final EnrollmentService enrollmentService;
    private final QuotaService quotaService;
    private final QuotaTransactionService transactionService;
    private final MerchantDiagnosisAuditMapper auditMapper;

    /** 注入商户授权、三类只读业务服务和审计存储。 */
    public MerchantQuotaDiagnosisService(MerchantService merchantService,
                                         EnrollmentService enrollmentService,
                                         QuotaService quotaService,
                                         QuotaTransactionService transactionService,
                                         MerchantDiagnosisAuditMapper auditMapper) {
        this.merchantService = merchantService;
        this.enrollmentService = enrollmentService;
        this.quotaService = quotaService;
        this.transactionService = transactionService;
        this.auditMapper = auditMapper;
    }

    /**
     * 能力：诊断指定商户某月的报名、额度和交易使用情况。
     *
     * @param operatorUserId 当前客服或管理员
     * @param operatorRole 当前角色
     * @param conversationId 当前会话
     * @param requestId 请求关联 ID
     * @param skillCode 当前 Skill
     * @param skillVersion 当前 Skill 版本
     * @param merchantNo 商户编号
     * @param month 月份 YYYY-MM
     * @return 结构化诊断结果
     * @throws BizException 商户不存在、无权限、月份非法或审计写入失败时抛出
     */
    public MerchantQuotaDiagnosisResult diagnose(String operatorUserId,
                                                 String operatorRole,
                                                 String conversationId,
                                                 String requestId,
                                                 String skillCode,
                                                 Integer skillVersion,
                                                 String merchantNo,
                                                 String month) {
        long start = System.currentTimeMillis();
        Long auditTenantId = null;
        try {
            // 步骤1：先做商户授权，越权失败时不触碰任何业务数据。
            Merchant merchant = merchantService.requireAuthorizedMerchant(
                    merchantNo, operatorUserId, operatorRole);
            auditTenantId = merchant.getTenantId();
            // 步骤2：所有业务查询均以商户 ownerUserId 为数据隔离条件。
            List<Enrollment> enrollments = enrollmentService.listByMonth(
                    merchant.getOwnerUserId(), month, QUERY_LIMIT);
            List<Quota> quotas = quotaService.list(
                    merchant.getOwnerUserId(), null, null, month, QUERY_LIMIT);
            List<QuotaTransaction> transactions = transactionService.listByMonth(
                    merchant.getOwnerUserId(), month, QUERY_LIMIT);
            // 步骤3：用确定性规则判断原因，不让模型猜测业务事实。
            MerchantQuotaDiagnosisResult result = buildResult(
                    merchant, month, enrollments, quotas, transactions, start);
            // 步骤4：敏感跨商户查询必须审计成功；审计不可写时 fail-closed。
            audit(auditTenantId, operatorUserId, operatorRole, conversationId, requestId,
                    skillCode, skillVersion, merchantNo, month, result.summary(),
                    result.outcomeCode(), "", "", elapsed(start), true);
            log.info("[merchant-diagnosis] success, operator={}, merchant={}, month={}, "
                            + "enrollments={}, quotas={}, transactions={}, outcome={}, costMs={}",
                    operatorUserId, merchantNo, month, enrollments.size(), quotas.size(),
                    transactions.size(), result.outcomeCode(), elapsed(start));
            return result;
        } catch (BizException e) {
            auditFailure(auditTenantId, operatorUserId, operatorRole, conversationId, requestId,
                    skillCode, skillVersion, merchantNo, month, e, start);
            log.warn("[merchant-diagnosis] denied/failed, operator={}, merchant={}, month={}, "
                            + "code={}", operatorUserId, merchantNo, month, e.getCode());
            throw e;
        } catch (Exception e) {
            auditFailure(auditTenantId, operatorUserId, operatorRole, conversationId, requestId,
                    skillCode, skillVersion, merchantNo, month, e, start);
            log.error("[merchant-diagnosis] unexpected failure, operator={}, merchant={}, month={}",
                    operatorUserId, merchantNo, month, e);
            throw new BizException(com.example.langchain4j.common.exception.ErrorCode.INTERNAL_ERROR,
                    "商户额度诊断失败，请稍后重试", e);
        }
    }

    /**
     * 根据三类数据生成结论、业务行和证据。
     *
     * 诊断顺序固定为：无报名、无额度、已用额度但无流水、额度未使用、已使用。
     *
     * @param merchant 已授权商户
     * @param month 查询月份
     * @param enrollments 报名记录
     * @param quotas 额度记录
     * @param transactions 交易流水
     * @param start 查询开始时间
     * @return 结构化诊断结果
     */
    private MerchantQuotaDiagnosisResult buildResult(Merchant merchant, String month,
                                                     List<Enrollment> enrollments,
                                                     List<Quota> quotas,
                                                     List<QuotaTransaction> transactions,
                                                     long start) {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(merchantRow(merchant));
        enrollments.forEach(item -> rows.add(enrollmentRow(item)));
        quotas.forEach(item -> rows.add(quotaRow(item)));
        transactions.forEach(item -> rows.add(transactionRow(item)));

        BigDecimal usedAmount = quotas.stream()
                .map(Quota::getUsedAmount)
                .filter(value -> value != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        String outcome;
        String summary;
        if (enrollments.isEmpty()) {
            outcome = "NO_ENROLLMENT";
            summary = "商户 " + merchant.getMerchantNo() + " 在 " + month
                    + " 没有查询到报名记录，因此当前不存在因报名产生的额度使用。";
        } else if (quotas.isEmpty()) {
            outcome = "NO_QUOTA";
            summary = "商户 " + merchant.getMerchantNo() + " 在 " + month
                    + " 有 " + enrollments.size() + " 条报名记录，但没有查询到关联额度。";
        } else if (transactions.isEmpty() && usedAmount.signum() > 0) {
            outcome = "LEDGER_MISMATCH";
            summary = "商户 " + merchant.getMerchantNo() + " 在 " + month
                    + " 的额度显示已用 " + usedAmount.toPlainString()
                    + " 元，但没有查询到交易流水，建议核对额度台账与交易数据。";
        } else if (transactions.isEmpty() && usedAmount.signum() == 0) {
            outcome = "QUOTA_UNUSED";
            summary = "商户 " + merchant.getMerchantNo() + " 在 " + month
                    + " 有 " + enrollments.size() + " 条报名记录和 " + quotas.size()
                    + " 条额度记录，已用额度为 0，且没有交易流水。";
        } else {
            outcome = "QUOTA_USED";
            summary = "商户 " + merchant.getMerchantNo() + " 在 " + month
                    + " 查询到 " + transactions.size() + " 条交易流水，额度已用 "
                    + usedAmount.toPlainString() + " 元。";
        }

        List<ToolEvidence> evidence = List.of(
                new ToolEvidence("MERCHANT", merchant.getMerchantNo(),
                        "商户 " + merchant.getMerchantNo(),
                        "商户名称=" + merchant.getMerchantName() + "，月份=" + month, 1.0),
                new ToolEvidence("ENROLLMENT", merchant.getMerchantNo(),
                        "报名记录", "报名 " + enrollments.size() + " 条", 1.0),
                new ToolEvidence("QUOTA", merchant.getMerchantNo(),
                        "额度记录", "额度 " + quotas.size() + " 条，已用 "
                        + usedAmount.toPlainString() + " 元", 1.0),
                new ToolEvidence("QUOTA_TRANSACTION", merchant.getMerchantNo(),
                        "交易流水", "交易 " + transactions.size() + " 条", 1.0)
        );
        return new MerchantQuotaDiagnosisResult(
                outcome, summary, rows, evidence, elapsed(start));
    }

    /** 商户业务行只暴露诊断所需字段。 */
    private Map<String, Object> merchantRow(Merchant merchant) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("recordType", "MERCHANT");
        row.put("merchantNo", merchant.getMerchantNo());
        row.put("merchantName", merchant.getMerchantName());
        return row;
    }

    /** 报名行脱敏手机号，保留业务定位和时间。 */
    private Map<String, Object> enrollmentRow(Enrollment enrollment) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("recordType", "ENROLLMENT");
        row.put("id", enrollment.getId());
        row.put("enrollmentNo", enrollment.getEnrollmentNo());
        row.put("applicantName", enrollment.getApplicantName());
        row.put("phone", maskPhone(enrollment.getPhone()));
        row.put("amount", amount(enrollment.getAmount()));
        row.put("createdAt", time(enrollment.getCreatedAt()));
        return row;
    }

    /** 额度行包含总额、已用、可用和关联报名。 */
    private Map<String, Object> quotaRow(Quota quota) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("recordType", "QUOTA");
        row.put("id", quota.getId());
        row.put("activityNo", quota.getActivityNo());
        row.put("enrollmentNo", quota.getEnrollmentNo());
        row.put("month", quota.getMonth());
        row.put("totalAmount", amount(quota.getTotalAmount()));
        row.put("usedAmount", amount(quota.getUsedAmount()));
        row.put("availableAmount", amount(quota.getAvailableAmount()));
        return row;
    }

    /** 交易行只暴露流水号、类型、金额和关联主键。 */
    private Map<String, Object> transactionRow(QuotaTransaction transaction) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("recordType", "QUOTA_TRANSACTION");
        row.put("id", transaction.getId());
        row.put("transactionNo", transaction.getTransactionNo());
        row.put("quotaId", transaction.getQuotaId());
        row.put("enrollmentId", transaction.getEnrollmentId());
        row.put("transactionType", transaction.getTransactionType());
        row.put("amount", amount(transaction.getAmount()));
        row.put("createdAt", time(transaction.getCreatedAt()));
        return row;
    }

    /** 写入成功审计；审计失败会向上抛出，避免敏感跨商户查询无记录。 */
    private void audit(Long tenantId, String operatorUserId, String operatorRole, String conversationId,
                       String requestId, String skillCode, Integer skillVersion,
                       String merchantNo, String month, String summary, String outcomeCode,
                       String errorCode, String errorMessage, long costMs, boolean success) {
        MerchantDiagnosisAudit audit = baseAudit(tenantId, operatorUserId, operatorRole, conversationId,
                requestId, skillCode, skillVersion, merchantNo, month, costMs);
        audit.setSuccess(success);
        audit.setOutcomeCode(outcomeCode);
        audit.setSummary(summary);
        audit.setErrorCode(errorCode);
        audit.setErrorMessage(errorMessage);
        auditMapper.insert(audit);
    }

    /** 失败审计尽力写入；审计本身失败只记录日志，不覆盖原始业务异常。 */
    private void auditFailure(Long tenantId, String operatorUserId, String operatorRole, String conversationId,
                              String requestId, String skillCode, Integer skillVersion,
                              String merchantNo, String month, Exception error, long start) {
        try {
            String code = error instanceof BizException biz
                    ? String.valueOf(biz.getCode()) : "INTERNAL_ERROR";
            audit(tenantId, operatorUserId, operatorRole, conversationId, requestId, skillCode,
                    skillVersion, merchantNo, month, "", "FAILED", code,
                    truncate(error.getMessage(), 500), elapsed(start), false);
        } catch (Exception auditError) {
            log.error("[merchant-diagnosis] failed audit write, operator={}, merchant={}",
                    operatorUserId, merchantNo, auditError);
        }
    }

    /** 构造审计公共字段，避免成功和失败分支字段漂移。 */
    private MerchantDiagnosisAudit baseAudit(Long tenantId, String operatorUserId, String operatorRole,
                                             String conversationId, String requestId,
                                             String skillCode, Integer skillVersion,
                                             String merchantNo, String month, long costMs) {
        MerchantDiagnosisAudit audit = new MerchantDiagnosisAudit();
        audit.setTenantId(tenantId);
        audit.setRequestId(requestId == null || requestId.isBlank() ? conversationId : requestId);
        audit.setOperatorUserId(operatorUserId);
        audit.setOperatorRole(operatorRole);
        audit.setConversationId(conversationId == null ? "" : conversationId);
        audit.setSkillCode(skillCode == null || skillCode.isBlank()
                ? SkillConstants.MERCHANT_QUOTA_USAGE_DIAGNOSIS : skillCode);
        audit.setSkillVersion(skillVersion);
        audit.setMerchantNo(merchantNo == null ? "" : merchantNo.trim().toUpperCase());
        audit.setMonth(month == null ? "" : month.trim());
        audit.setDurationMs(costMs);
        return audit;
    }

    /** 手机号脱敏，保留前三后四。 */
    private String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return "";
        }
        return phone.length() <= 7 ? "***"
                : phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    /** BigDecimal 转稳定展示字符串。 */
    private String amount(BigDecimal value) {
        return value == null ? "0" : value.toPlainString();
    }

    /** 时间转 ISO 文本。 */
    private String time(java.time.OffsetDateTime value) {
        return value == null ? "" : value.toString();
    }

    /** 截断错误文本，避免异常堆栈信息无限写入数据库。 */
    private String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 计算耗时。 */
    private long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }
}
