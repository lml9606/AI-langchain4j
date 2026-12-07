package com.example.langchain4j.space;

import jakarta.validation.constraints.NotBlank;

/**
 * 空间切换请求。
 */
public record SpaceSwitchRequest(@NotBlank(message = "tenantCode 不能为空") String tenantCode) {
}
