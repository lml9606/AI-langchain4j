package com.example.langchain4j.business.merchant;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 跨商户诊断审计：记录每次客服查询商户业务数据的请求、结果和耗时。
 */
@Data
public class MerchantDiagnosisAudit {

    private Long id;
    /** 所属企业空间。 */
    private Long tenantId;
    /** 请求关联 ID。 */
    private String requestId;
    /** 操作客服或管理员。 */
    private String operatorUserId;
    /** 操作角色。 */
    private String operatorRole;
    /** 关联会话。 */
    private String conversationId;
    /** 使用的 Skill 编码。 */
    private String skillCode;
    /** 使用的 Skill 版本。 */
    private Integer skillVersion;
    /** 查询商户编号。 */
    private String merchantNo;
    /** 查询月份。 */
    private String month;
    /** 查询是否成功完成。 */
    private boolean success;
    /** 业务诊断结论。 */
    private String outcomeCode;
    /** 结果摘要。 */
    private String summary;
    /** 错误码。 */
    private String errorCode;
    /** 错误信息。 */
    private String errorMessage;
    /** 总耗时毫秒。 */
    private Long durationMs;
    private OffsetDateTime createdAt;
}
