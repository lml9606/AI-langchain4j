package com.example.langchain4j.space;

/**
 * 当前用户可切换的空间摘要。
 */
public record SpaceView(String tenantCode,
                        String name,
                        String spaceType,
                        String role,
                        Long departmentId) {
}
