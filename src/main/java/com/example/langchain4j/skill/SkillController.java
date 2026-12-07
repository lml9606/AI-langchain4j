package com.example.langchain4j.skill;

import com.example.langchain4j.auth.security.RequireRole;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.auth.security.UserRole;
import com.example.langchain4j.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Skill 管理接口：创建身份、发布版本、停用、恢复和回滚。
 */
@RestController
@RequestMapping("/api/skills")
@RequireRole(UserRole.ADMIN)
public class SkillController {

    private final SkillService skillService;

    /** 注入 Skill 配置服务。 */
    public SkillController(SkillService skillService) {
        this.skillService = skillService;
    }

    /** 查询全部 Skill。 */
    @GetMapping
    public ApiResponse<List<AgentSkill>> list() {
        return ApiResponse.success(skillService.list());
    }

    /** 查询 Skill 详情。 */
    @GetMapping("/{skillCode}")
    public ApiResponse<AgentSkill> get(@PathVariable String skillCode) {
        return ApiResponse.success(skillService.get(skillCode));
    }

    /** 查询历史版本。 */
    @GetMapping("/{skillCode}/versions")
    public ApiResponse<List<AgentSkillVersion>> versions(@PathVariable String skillCode) {
        return ApiResponse.success(skillService.versions(skillCode));
    }

    /** 创建 Skill 身份。 */
    @PostMapping
    public ApiResponse<AgentSkill> create(@Valid @RequestBody SkillCreateRequest request) {
        return ApiResponse.success(skillService.create(request, UserContext.require()));
    }

    /** 发布新版本；服务端重新校验 manifest。 */
    @PostMapping("/{skillCode}/versions")
    public ApiResponse<AgentSkillVersion> publish(
            @PathVariable String skillCode,
            @Valid @RequestBody SkillPublishRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ApiResponse.success(
                skillService.publish(skillCode, request, UserContext.require(), idempotencyKey));
    }

    /** 紧急停用整个 Skill。 */
    @PostMapping("/{skillCode}/disable")
    public ApiResponse<AgentSkill> disable(
            @PathVariable String skillCode,
            @RequestParam(required = false) String reason) {
        return ApiResponse.success(
                skillService.disable(skillCode, reason, UserContext.require()));
    }

    /** 恢复整个 Skill。 */
    @PostMapping("/{skillCode}/enable")
    public ApiResponse<AgentSkill> enable(
            @PathVariable String skillCode,
            @RequestParam(required = false) String reason) {
        return ApiResponse.success(
                skillService.enable(skillCode, reason, UserContext.require()));
    }

    /** 回滚到指定已发布版本。 */
    @PostMapping("/{skillCode}/rollback/{version}")
    public ApiResponse<AgentSkill> rollback(
            @PathVariable String skillCode,
            @PathVariable int version,
            @RequestParam(required = false) String reason) {
        return ApiResponse.success(
                skillService.rollback(skillCode, version, reason, UserContext.require()));
    }
}
