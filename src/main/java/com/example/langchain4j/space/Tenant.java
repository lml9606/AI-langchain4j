package com.example.langchain4j.space;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 用户空间租户：PERSONAL 为个人空间，BUSINESS 为企业空间。
 */
@Data
public class Tenant {
    private Long id;
    private String tenantCode;
    private String name;
    private String spaceType;
    private String ownerUserId;
    private String status;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
