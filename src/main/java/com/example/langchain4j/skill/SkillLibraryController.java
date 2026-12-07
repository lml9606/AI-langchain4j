package com.example.langchain4j.skill;

import com.example.langchain4j.common.response.ApiResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户技能库接口：浏览、安装和卸载当前空间可用 Skill。
 */
@RestController
@RequestMapping("/api/skill-library")
public class SkillLibraryController {

    private final SkillLibraryService skillLibraryService;

    /** 注入技能库服务。 */
    public SkillLibraryController(SkillLibraryService skillLibraryService) {
        this.skillLibraryService = skillLibraryService;
    }

    /** 查询当前空间的可安装 Skill。 */
    @GetMapping
    public ApiResponse<List<SkillLibraryItem>> library() {
        return ApiResponse.success(skillLibraryService.library());
    }

    /** 安装 Skill 到当前空间当前用户。 */
    @PostMapping("/{skillCode}/install")
    public ApiResponse<Void> install(@PathVariable String skillCode) {
        skillLibraryService.install(skillCode);
        return ApiResponse.success();
    }

    /** 从当前空间当前用户卸载 Skill。 */
    @DeleteMapping("/{skillCode}/install")
    public ApiResponse<Void> uninstall(@PathVariable String skillCode) {
        skillLibraryService.uninstall(skillCode);
        return ApiResponse.success();
    }
}
