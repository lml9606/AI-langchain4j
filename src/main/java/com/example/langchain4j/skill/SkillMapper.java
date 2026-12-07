package com.example.langchain4j.skill;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * Skill、版本和配置审计的持久层。
 */
@Mapper
public interface SkillMapper {

    /** 查询全部 Skill，供管理员管理页展示。 */
    List<AgentSkill> selectAll();

    /** 按稳定编码查询 Skill。 */
    AgentSkill selectByCode(@Param("skillCode") String skillCode);

    /** 按稳定编码加行锁查询，发布/回滚时串行化当前指针更新。 */
    AgentSkill selectByCodeForUpdate(@Param("skillCode") String skillCode);

    /** 插入 Skill 聚合根；编码唯一冲突时返回 0。 */
    int insertSkill(AgentSkill skill);

    /** 更新当前生效版本指针。 */
    int updateCurrentVersion(@Param("id") long id,
                             @Param("versionId") long versionId,
                             @Param("version") int version,
                             @Param("updatedBy") String updatedBy);

    /** 更新整个 Skill 运行状态。 */
    int updateRuntimeStatus(@Param("id") long id,
                            @Param("status") String status,
                            @Param("updatedBy") String updatedBy);

    /** 查询指定版本。 */
    AgentSkillVersion selectVersionById(@Param("id") long id);

    /** 查询指定 Skill 和版本号。 */
    AgentSkillVersion selectVersion(@Param("skillId") long skillId,
                                    @Param("version") int version);

    /** 查询 Skill 全部历史版本，按版本倒序。 */
    List<AgentSkillVersion> selectVersions(@Param("skillId") long skillId);

    /** 查询 Skill 当前最大版本号；无版本时返回 null。 */
    Integer selectMaxVersion(@Param("skillId") long skillId);

    /** 插入不可变版本快照。 */
    int insertVersion(AgentSkillVersion version);

    /** 写入配置审计。 */
    int insertAudit(SkillAudit audit);

    /** 按发布幂等键查询既有审计，用于返回首次发布结果。 */
    SkillAudit selectAuditByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey);
}
