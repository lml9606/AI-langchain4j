package com.example.langchain4j.space;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 空间、成员和部门持久层。
 */
@Mapper
public interface TenantMapper {
    int insertTenant(Tenant tenant);
    Tenant selectTenantById(@Param("id") long id);
    Tenant selectTenantByCode(@Param("tenantCode") String tenantCode);
    Tenant selectPersonalTenant(@Param("ownerUserId") String ownerUserId);
    List<SpaceView> selectSpacesByUser(@Param("userId") String userId);
    TenantMember selectMember(@Param("tenantId") long tenantId,
                              @Param("userId") String userId);
    int insertMember(@Param("tenantId") long tenantId,
                     @Param("userId") String userId,
                     @Param("departmentId") Long departmentId,
                     @Param("roleCode") String roleCode,
                     @Param("singleBusinessKey") String singleBusinessKey);
    int countOtherBusinessMembership(@Param("userId") String userId,
                                     @Param("tenantId") long tenantId);
    int insertDepartment(Department department);
    Department selectDepartment(@Param("id") long id);
    List<Department> selectDepartments(@Param("tenantId") long tenantId);
}
