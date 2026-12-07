package com.example.langchain4j.skill;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 企业 Skill 授权持久层。
 */
@Mapper
public interface SkillGrantMapper {
    int upsertGrant(@Param("tenantId") long tenantId,
                    @Param("skillId") long skillId,
                    @Param("principalType") String principalType,
                    @Param("principalId") String principalId,
                    @Param("enabled") boolean enabled,
                    @Param("grantedBy") String grantedBy);

    /**
     * 查询用户在部门、角色和个人维度获得的 Skill 主键集合。
     */
    List<Long> selectGrantedSkillIds(@Param("tenantId") long tenantId,
                                     @Param("userId") String userId,
                                     @Param("departmentId") Long departmentId,
                                     @Param("roleCode") String roleCode);
}
