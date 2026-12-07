package com.example.langchain4j.space;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 租户成员关系：企业空间中的用户、部门和有效角色。
 */
@Data
public class TenantMember {
    private Long id;
    private Long tenantId;
    private String userId;
    private Long departmentId;
    private String roleCode;
    private String status;
    private OffsetDateTime joinedAt;
    private OffsetDateTime updatedAt;
}
