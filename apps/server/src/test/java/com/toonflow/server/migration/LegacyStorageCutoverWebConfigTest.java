package com.toonflow.server.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.GlobalExceptionHandler;
import com.toonflow.server.config.LegacyStorageCutoverInterceptor;
import com.toonflow.server.config.LegacyStorageCutoverWebConfig;
import com.toonflow.server.controller.ffmpeg.FfmpegController;
import com.toonflow.server.service.ffmpeg.FfmpegInstallService;
import com.toonflow.server.service.ffmpeg.FfmpegModels.DownloadState;
import com.toonflow.server.service.migration.LegacyStorageMigrationService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LegacyStorageCutoverWebConfigTest {
    private static final CurrentUser ADMIN = new CurrentUser(1, "admin", "管理员", "admin", "session");
    private static final CurrentUser MEMBER = new CurrentUser(2, "member", "成员", "user", "session");

    @Test
    void cutoverPreservesFfmpegInstallationEndpointsAndRoleChecks() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(MvcConfiguration.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.ready").value(true));
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("idle"));
            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, ADMIN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"source\":\"fixture\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("downloading"));
            mvc.perform(post("/api/ffmpeg/cancel").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("cancelled"));
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/ffmpeg/cancel").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/ffmpeg/execute"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("LEGACY_STORAGE_DISABLED"));
            mvc.perform(get("/api/assets/list"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("LEGACY_STORAGE_DISABLED"));
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({LegacyStorageCutoverWebConfig.class, LegacyStorageCutoverInterceptor.class,
            FfmpegController.class, GlobalExceptionHandler.class, LegacyEndpoints.class})
    static class MvcConfiguration {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        LegacyStorageMigrationService legacyStorageMigrationService() {
            LegacyStorageMigrationService service = mock(LegacyStorageMigrationService.class);
            when(service.legacyEndpointsDisabled()).thenReturn(true);
            return service;
        }

        @Bean
        FfmpegInstallService ffmpegInstallService() {
            FfmpegInstallService service = mock(FfmpegInstallService.class);
            when(service.ready()).thenReturn(true);
            when(service.progress()).thenReturn(DownloadState.idle());
            when(service.download("fixture")).thenReturn(new DownloadState("downloading", null, 0, null, null));
            when(service.cancel()).thenReturn(new DownloadState("cancelled", null, 0, null, null));
            return service;
        }
    }

    /** 替代必须被切换门拦截的旧磁盘入口，避免测试真实本地业务文件。 */
    @RestController
    static class LegacyEndpoints {
        @PostMapping("/api/ffmpeg/execute")
        String execute() {
            return "legacy execution";
        }

        @GetMapping("/api/assets/list")
        String list() {
            return "legacy assets";
        }
    }
}
