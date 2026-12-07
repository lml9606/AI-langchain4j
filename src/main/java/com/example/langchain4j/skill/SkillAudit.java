package com.example.langchain4j.skill;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * Skill 配置审计记录：创建、发布、停用、恢复和回滚均落一行。
 */
@Data
public class SkillAudit {

    /** 数据库主键。 */
    private Long id;
    /** Skill 主键。 */
    private Long skillId;
    /** 目标版本主键，可为空。 */
    private Long versionId;
    /** 操作类型。 */
    private String action;
    /** 操作前 checksum。 */
    private String beforeChecksum;
    /** 操作后 checksum。 */
    private String afterChecksum;
    /** 操作人。 */
    private String operator;
    /** 操作原因。 */
    private String reason;
    /** 幂等键，可为空。 */
    private String idempotencyKey;
    /** 创建时间。 */
    private OffsetDateTime createdAt;
}
