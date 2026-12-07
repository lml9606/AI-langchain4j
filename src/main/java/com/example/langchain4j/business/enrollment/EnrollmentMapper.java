package com.example.langchain4j.business.enrollment;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 报名表 Mapper：所有用户侧读写都带 user_id 条件，防止水平越权。
 */
@Mapper
public interface EnrollmentMapper {

    int insert(Enrollment enrollment);

    Enrollment selectById(@Param("id") long id, @Param("userId") String userId);

    Enrollment selectByEnrollmentNo(@Param("enrollmentNo") String enrollmentNo,
                                    @Param("userId") String userId);

    List<Enrollment> selectByUserId(@Param("userId") String userId,
                                    @Param("limit") int limit);

    /** 按归属用户和左闭右开时间窗查询报名，供跨商户月度诊断使用。 */
    List<Enrollment> selectByUserIdAndPeriod(@Param("userId") String userId,
                                             @Param("start") OffsetDateTime start,
                                             @Param("end") OffsetDateTime end,
                                             @Param("limit") int limit);

    int update(Enrollment enrollment);

    int delete(@Param("id") long id, @Param("userId") String userId);
}
