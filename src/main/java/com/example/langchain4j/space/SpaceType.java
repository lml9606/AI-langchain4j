package com.example.langchain4j.space;

/**
 * 用户空间类型：个人空间与企业空间。
 */
public enum SpaceType {
    PERSONAL,
    BUSINESS;

    /**
     * 解析空间类型；未知值返回 null。
     *
     * @param value 文本值
     * @return 合法类型或 null
     */
    public static SpaceType parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
