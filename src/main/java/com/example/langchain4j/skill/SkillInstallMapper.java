package com.example.langchain4j.skill;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 用户 Skill 安装状态持久层。
 */
@Mapper
public interface SkillInstallMapper {
    int upsertInstall(@Param("tenantId") long tenantId,
                      @Param("userSubject") String userSubject,
                      @Param("skillId") long skillId,
                      @Param("version") int version);

    int setInstallStatus(@Param("tenantId") long tenantId,
                         @Param("userSubject") String userSubject,
                         @Param("skillId") long skillId,
                         @Param("status") String status);

    List<Long> selectActiveSkillIds(@Param("tenantId") long tenantId,
                                    @Param("userSubject") String userSubject);
}
