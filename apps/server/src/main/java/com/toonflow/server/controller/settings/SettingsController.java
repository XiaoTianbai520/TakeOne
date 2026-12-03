package com.toonflow.server.controller.settings;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.settings.PersonalizationService;
import com.toonflow.server.service.settings.SettingsService;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第一组：个人系统设置与个性化（契约 3.1）。全部读写绑定当前会话用户。 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {
    private final SettingsService settingsService;
    private final PersonalizationService personalizationService;
    private final UserIdentity identity;

    public SettingsController(SettingsService settingsService, PersonalizationService personalizationService,
            UserIdentity identity) {
        this.settingsService = settingsService;
        this.personalizationService = personalizationService;
        this.identity = identity;
    }

    @GetMapping("/get")
    public ApiResponse<JsonNode> get(HttpServletRequest request) {
        return ApiResponse.success(settingsService.get(identity.resolve(request)));
    }

    @PutMapping("/save")
    public ApiResponse<JsonNode> save(@RequestBody JsonNode body, HttpServletRequest request) {
        // 提交后同步在该用户快照上完成（事务 afterCommit），因此保存成功即可被后续请求读到。
        return new ApiResponse<>(200, settingsService.save(identity.resolve(request), body), "设置已保存");
    }

    /** 系统内置常量模板，不涉及用户数据。 */
    @GetMapping("/systemPrompt")
    public ApiResponse<Map<String, Object>> systemPrompt() {
        return ApiResponse.success(settingsService.systemPrompt());
    }

    @GetMapping("/personalization/get")
    public ApiResponse<PersonalizationService.DocumentSnapshot> getPersonalization(
            @RequestParam(required = false) String document, HttpServletRequest request) {
        return ApiResponse.success(personalizationService.get(identity.resolve(request), document));
    }

    @PutMapping("/personalization/save")
    public ApiResponse<PersonalizationService.DocumentSnapshot> savePersonalization(@RequestBody JsonNode body,
            HttpServletRequest request) {
        return new ApiResponse<>(200, personalizationService.save(identity.resolve(request), body), "保存成功");
    }
}
