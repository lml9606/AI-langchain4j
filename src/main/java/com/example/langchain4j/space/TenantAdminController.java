package com.example.langchain4j.space;

import com.example.langchain4j.auth.security.RequireRole;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 企业空间管理接口：创建企业、部门和成员。
 */
@RestController
@RequestMapping("/api/tenants")
public class TenantAdminController {

    private final SpaceService spaceService;

    /** 注入空间服务。 */
    public TenantAdminController(SpaceService spaceService) {
        this.spaceService = spaceService;
    }

    /** 平台管理员创建企业空间并自动成为企业管理员。 */
    @PostMapping
    @RequireRole(UserRole.ADMIN)
    public ApiResponse<Tenant> create(@Valid @RequestBody BusinessTenantCreateRequest request) {
        return ApiResponse.success(
                spaceService.createBusinessTenant(request, UserContext.actorId()));
    }

    /** 当前企业创建部门。 */
    @PostMapping("/departments")
    @RequireRole(UserRole.ADMIN)
    public ApiResponse<Department> createDepartment(
            @Valid @RequestBody DepartmentCreateRequest request) {
        return ApiResponse.success(spaceService.createDepartment(request));
    }

    /** 查询当前企业部门。 */
    @GetMapping("/departments")
    @RequireRole(UserRole.ADMIN)
    public ApiResponse<List<Department>> departments() {
        return ApiResponse.success(spaceService.departments());
    }

    /** 当前企业添加成员。 */
    @PostMapping("/members")
    @RequireRole(UserRole.ADMIN)
    public ApiResponse<Void> addMember(@Valid @RequestBody MemberAddRequest request) {
        spaceService.addMember(request);
        return ApiResponse.success();
    }
}
