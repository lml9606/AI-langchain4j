package com.example.langchain4j.space;

import com.example.langchain4j.auth.dto.LoginResponse;
import com.example.langchain4j.auth.security.UserContext;
import com.example.langchain4j.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户空间切换接口。
 */
@RestController
@RequestMapping("/api/spaces")
public class SpaceController {

    private final SpaceService spaceService;

    /** 注入空间服务。 */
    public SpaceController(SpaceService spaceService) {
        this.spaceService = spaceService;
    }

    /** 查询当前用户可进入的个人和企业空间。 */
    @GetMapping
    public ApiResponse<List<SpaceView>> list() {
        return ApiResponse.success(spaceService.listSpaces(UserContext.actorId()));
    }

    /** 切换到指定空间并返回新 Token。 */
    @PostMapping("/switch")
    public ApiResponse<LoginResponse> switchSpace(@Valid @RequestBody SpaceSwitchRequest request) {
        return ApiResponse.success(
                spaceService.switchSpace(UserContext.actorId(), request.tenantCode()));
    }
}
