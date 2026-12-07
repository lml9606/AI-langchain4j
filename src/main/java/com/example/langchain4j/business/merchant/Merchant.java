package com.example.langchain4j.business.merchant;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 商户主数据：商户编号用于客服查询，ownerUserId 关联该商户的报名与额度数据。
 */
@Data
public class Merchant {

    /** 数据库主键。 */
    private Long id;
    /** 所属企业空间。 */
    private Long tenantId;
    /** 稳定商户编号。 */
    private String merchantNo;
    /** 展示名称。 */
    private String merchantName;
    /** 报名、额度、交易数据归属用户。 */
    private String ownerUserId;
    /** ACTIVE / DISABLED。 */
    private String status;
    /** 创建人。 */
    private String createdBy;
    /** 最后修改人。 */
    private String updatedBy;
    /** 创建时间。 */
    private OffsetDateTime createdAt;
    /** 更新时间。 */
    private OffsetDateTime updatedAt;
}
