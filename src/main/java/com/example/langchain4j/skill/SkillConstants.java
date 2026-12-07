package com.example.langchain4j.skill;

/**
 * Skill 稳定编码与工具名常量。
 *
 * 这些值会写入数据库、图状态、审计记录和评测集，属于外部契约；修改时需要同步迁移和测试。
 */
public final class SkillConstants {

    /** 当前首个生产 Skill：客服诊断授权商户的本月额度使用情况。 */
    public static final String MERCHANT_QUOTA_USAGE_DIAGNOSIS = "merchant_quota_usage_diagnosis";

    /** 商户额度诊断只能调用这一个聚合只读工具。 */
    public static final String TOOL_DIAGNOSE_MERCHANT_QUOTA_USAGE = "diagnose_merchant_quota_usage";

    /** 路由模型未选择 Skill 时使用的稳定返回值。 */
    public static final String NONE = "NONE";

    /** 常量类禁止实例化。 */
    private SkillConstants() {
    }
}
