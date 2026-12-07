package com.example.langchain4j.skill;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * Skill 聚合根：保存稳定编码、展示信息和当前运行指针。
 *
 * 版本内容存放在 {@link AgentSkillVersion}；本对象只决定整个 Skill 是否可运行以及哪个版本生效。
 */
@Data
public class AgentSkill {

    /** 数据库主键。 */
    private Long id;
    /** 稳定业务编码，创建后不可修改。 */
    private String skillCode;
    /** 展示名称。 */
    private String name;
    /** 产品说明。 */
    private String description;
    /** ACTIVE / DISABLED / DEPRECATED。 */
    private String runtimeStatus;
    /** SYSTEM / TENANT / PERSONAL。 */
    private String scopeType;
    /** PERSONAL / BUSINESS / ALL。 */
    private String spaceScope;
    /** 企业 Skill 所有者租户。 */
    private Long ownerTenantId;
    /** 个人 Skill 所有者用户。 */
    private String ownerUserId;
    /** 当前生效版本主键，可为空。 */
    private Long currentVersionId;
    /** 当前生效版本号，可为空。 */
    private Integer currentVersion;
    /** 创建人。 */
    private String createdBy;
    /** 最后修改人。 */
    private String updatedBy;
    /** 创建时间。 */
    private OffsetDateTime createdAt;
    /** 更新时间。 */
    private OffsetDateTime updatedAt;
}
