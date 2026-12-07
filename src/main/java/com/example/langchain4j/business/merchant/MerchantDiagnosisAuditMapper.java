package com.example.langchain4j.business.merchant;

import org.apache.ibatis.annotations.Mapper;

/**
 * 跨商户诊断审计持久层。
 */
@Mapper
public interface MerchantDiagnosisAuditMapper {

    /** 插入一条诊断审计；调用方确保敏感内容已限制长度。 */
    int insert(MerchantDiagnosisAudit audit);
}
