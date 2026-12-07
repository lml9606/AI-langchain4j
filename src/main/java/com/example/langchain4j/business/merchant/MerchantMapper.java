package com.example.langchain4j.business.merchant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 商户与客服授权范围持久层。
 */
@Mapper
public interface MerchantMapper {

    /** 插入商户；商户编号或归属用户冲突时返回 0。 */
    int insert(Merchant merchant);

    /** 按商户编号查询。 */
    Merchant selectByNo(@Param("tenantId") long tenantId,
                        @Param("merchantNo") String merchantNo);

    /** 按商户编号加行锁查询。 */
    Merchant selectByNoForUpdate(@Param("tenantId") long tenantId,
                                 @Param("merchantNo") String merchantNo);

    /** 查询全部商户。 */
    List<Merchant> selectAll(@Param("tenantId") long tenantId);

    /** 更新展示名称、归属用户和状态。 */
    int update(Merchant merchant);

    /** 新增或更新客服授权。 */
    int upsertSupportScope(@Param("supportUserId") String supportUserId,
                           @Param("merchantId") long merchantId,
                           @Param("enabled") boolean enabled,
                           @Param("grantedBy") String grantedBy);

    /** 判断客服是否拥有指定商户的有效授权。 */
    int countEnabledSupportScope(@Param("supportUserId") String supportUserId,
                                 @Param("merchantId") long merchantId);
}
