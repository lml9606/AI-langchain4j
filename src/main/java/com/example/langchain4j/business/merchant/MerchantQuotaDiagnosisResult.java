package com.example.langchain4j.business.merchant;

import com.example.langchain4j.tool.api.model.ToolEvidence;

import java.util.List;
import java.util.Map;

/**
 * 商户额度诊断结果：业务行用于前端展示，摘要和证据用于回答与审计。
 */
public record MerchantQuotaDiagnosisResult(String outcomeCode,
                                           String summary,
                                           List<Map<String, Object>> businessData,
                                           List<ToolEvidence> evidence,
                                           long costMs) {

    /** 归一化为不可变集合，避免调用方修改结果。 */
    public MerchantQuotaDiagnosisResult {
        businessData = businessData == null ? List.of() : List.copyOf(businessData);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
    }
}
