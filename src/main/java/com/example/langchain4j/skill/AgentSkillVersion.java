package com.example.langchain4j.skill;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * Skill 不可变版本快照。
 *
 * 同一 Skill 的版本号单调递增；发布后的清单和 checksum 不允许原地修改。
 */
@Data
public class AgentSkillVersion {

    /** 数据库主键。 */
    private Long id;
    /** 所属 Skill 主键。 */
    private Long skillId;
    /** Skill 内递增版本号。 */
    private Integer version;
    /** DRAFT / VALIDATING / VALIDATION_FAILED / READY / PUBLISHED / DEPRECATED。 */
    private String status;
    /** 预注册工作流类型。 */
    private String workflowType;
    /** 规范化 JSON 清单原文。 */
    private String manifestJson;
    /** manifest 文本的 SHA-256。 */
    private String manifestChecksum;
    /** 发布人。 */
    private String publishedBy;
    /** 发布时间。 */
    private OffsetDateTime publishedAt;
    /** 创建时间。 */
    private OffsetDateTime createdAt;
}
