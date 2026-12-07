package com.example.langchain4j.skill;

import com.example.langchain4j.auth.security.RequireRole;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 企业 Skill 授权接口。
 */
@RestController
@RequestMapping("/api/skills")
@RequireRole(UserRole.ADMIN)
public class SkillGrantController {

    private final SkillLibraryService skillLibraryService;

    /** 注入技能库授权服务。 */
    public SkillGrantController(SkillLibraryService skillLibraryService) {
        this.skillLibraryService = skillLibraryService;
    }

    /** 授权或撤销给用户、部门、角色。 */
    @PostMapping("/{skillCode}/grants")
    public ApiResponse<Void> grant(@PathVariable String skillCode,
                                   @Valid @RequestBody SkillGrantRequest request) {
        skillLibraryService.grant(skillCode, request);
        return ApiResponse.success();
    }
}
