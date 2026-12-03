package com.toonflow.server.controller.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.auth.AuthService;
import com.toonflow.server.service.auth.AuthUserProfile;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第七组：账号认证与个人资料（契约 3.7.1 ~ 3.7.7）。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping("/bootstrap")
    public ApiResponse<Map<String, Object>> bootstrap() {
        return ApiResponse.success(auth.bootstrap());
    }

    @PostMapping("/register")
    public ApiResponse<AuthUserProfile> register(@RequestBody(required = false) JsonNode body,
            HttpServletRequest request, HttpServletResponse response) {
        return new ApiResponse<>(200, auth.register(body, request, response), "注册成功");
    }

    @PostMapping("/login")
    public ApiResponse<AuthUserProfile> login(@RequestBody(required = false) JsonNode body,
            HttpServletRequest request, HttpServletResponse response) {
        return new ApiResponse<>(200, auth.login(body, request, response), "登录成功");
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@RequestAttribute(CurrentUser.ATTRIBUTE)
            CurrentUser current, HttpServletRequest request, HttpServletResponse response) {
        auth.logout(current, request, response);
        return new ApiResponse<>(200, null, "已退出登录");
    }

    @GetMapping("/me")
    public ApiResponse<AuthUserProfile> me(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) {
        return ApiResponse.success(auth.me(current));
    }

    @PatchMapping("/profile")
    public ApiResponse<AuthUserProfile> profile(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) JsonNode body) {
        return new ApiResponse<>(200, auth.updateProfile(current, body), "个人资料已更新");
    }

    @PutMapping("/password")
    public ApiResponse<Void> password(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) JsonNode body) {
        auth.changePassword(current, body);
        return new ApiResponse<>(200, null, "密码已修改");
    }
}
