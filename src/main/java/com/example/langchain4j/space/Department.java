package com.example.langchain4j.space;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 企业部门节点，parentId 为空表示根部门。
 */
@Data
public class Department {
    private Long id;
    private Long tenantId;
    private Long parentId;
    private String deptCode;
    private String name;
    private String status;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
