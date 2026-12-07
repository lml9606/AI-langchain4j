package com.example.langchain4j.skill;

/**
 * 技能库卡片：展示可用状态、版本和安装状态。
 */
public record SkillLibraryItem(String skillCode,
                               String name,
                               String description,
                               String routingDescription,
                               int version,
                               String scopeType,
                               boolean installed) {
}
