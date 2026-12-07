package com.example.langchain4j.skill;

/**
 * Skill 可引用的预注册工作流类型。
 *
 * 数据库只能引用这里已经实现的类型，禁止通过配置定义任意执行逻辑。
 */
public enum SkillWorkflowType {

    /** 客服按商户编号和月份诊断报名、额度、交易三表。 */
    MERCHANT_QUOTA_DIAGNOSIS;

    /**
     * 解析工作流类型；空值或未知值返回 null，由发布校验拒绝。
     *
     * @param value 数据库或请求中的工作流文本
     * @return 合法工作流类型；非法值返回 null
     */
    public static SkillWorkflowType parse(String value) {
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
