package com.toonflow.server.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.GlobalExceptionHandler;
import com.toonflow.server.config.LegacyStorageCutoverInterceptor;
import com.toonflow.server.config.LegacyStorageCutoverWebConfig;
import com.toonflow.server.controller.ffmpeg.FfmpegController;
import com.toonflow.server.service.ffmpeg.FfmpegInstallService;
import com.toonflow.server.service.ffmpeg.FfmpegModels;
import com.toonflow.server.service.ffmpeg.FfmpegModels.DownloadState;
import com.toonflow.server.service.migration.LegacyStorageMigrationService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LegacyStorageCutoverWebConfigTest {
    private static final CurrentUser ADMIN = new CurrentUser(1, "admin", "管理员", "admin", "session");
    private static final CurrentUser MEMBER = new CurrentUser(2, "member", "成员", "user", "session");

    @Test
    void cutoverPreservesFfmpegInstallationEndpointsAndRoleChecks() throws Exception {
        try (AnnotationConfigWebApplicationContext context = openContext(true)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.ready").value(true))
                    .andExpect(jsonPath("$.data.target").value("win32-x64"))
                    .andExpect(jsonPath("$.data.directory").value("C:\\TakeOne\\data\\ffmpeg\\win32-x64"))
                    .andExpect(jsonPath("$.data.sources[0].id").value("npmmirror"))
                    .andExpect(jsonPath("$.data.tools.ffmpeg.origin").value("download"))
                    .andExpect(jsonPath("$.data.config.mode").value("auto"))
                    .andExpect(jsonPath("$.data.download.phase").value("idle"));
            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.ready").value(true))
                    .andExpect(jsonPath("$.data.tools").doesNotExist())
                    .andExpect(jsonPath("$.data.directory").doesNotExist())
                    .andExpect(jsonPath("$.data.download").doesNotExist());
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.phase").value("idle"))
                    .andExpect(jsonPath("$.data.received").value(0));
            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, ADMIN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"source\":\"fixture\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.phase").value("downloading"))
                    .andExpect(jsonPath("$.data.file").value("ffmpeg"))
                    .andExpect(jsonPath("$.data.received").value(512))
                    .andExpect(jsonPath("$.data.total").value(1024))
                    .andExpect(jsonPath("$.message").value("已开始下载 FFmpeg"));
            mvc.perform(post("/api/ffmpeg/cancel").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.phase").value("cancelled"))
                    .andExpect(jsonPath("$.message").value("已取消下载"));
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.data.code").value("FORBIDDEN_ROLE"))
                    .andExpect(jsonPath("$.message").value("需要系统管理员权限"));
            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, MEMBER)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"source\":\"fixture\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.data.code").value("FORBIDDEN_ROLE"));
            mvc.perform(post("/api/ffmpeg/cancel").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.data.code").value("FORBIDDEN_ROLE"));
            mvc.perform(post("/api/ffmpeg/execute"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("LEGACY_STORAGE_DISABLED"));
            mvc.perform(get("/api/assets/list"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("LEGACY_STORAGE_DISABLED"));
            StubFfmpegInstallService install = context.getBean(StubFfmpegInstallService.class);
            assertEquals(List.of("fixture"), install.downloadSources);
            assertEquals(1, install.cancelCalls);
        }
    }

    @Test
    void cutoverRejectsInvalidDownloadRequestsBeforeCallingInstallService() throws Exception {
        try (AnnotationConfigWebApplicationContext context = openContext(true)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("参数错误"));
            for (String body : List.of("{}", "{\"source\":\"\"}", "{\"source\":123}",
                    "{\"source\":\"" + "x".repeat(41) + "\"}")) {
                mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, ADMIN)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.message").value("参数错误"));
            }

            StubFfmpegInstallService install = context.getBean(StubFfmpegInstallService.class);
            assertEquals(List.of(), install.downloadSources);
            assertEquals(0, install.cancelCalls);
        }
    }

    @Test
    void rollbackRestoresLegacyEndpointsWhileFfmpegSettingsStayAvailable() throws Exception {
        try (AnnotationConfigWebApplicationContext context = openContext(false)) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            // 回滚（legacy 态）：旧 /api/ffmpeg/execute 与 /api/assets/** 恢复，设置管理接口权限不变。
            mvc.perform(post("/api/ffmpeg/execute"))
                    .andExpect(status().isOk()).andExpect(content().string("legacy execution"));
            mvc.perform(get("/api/assets/list"))
                    .andExpect(status().isOk()).andExpect(content().string("legacy assets"));
            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.tools.ffmpeg.origin").value("download"));
            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.ready").value(true));
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("idle"));
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.code").value("FORBIDDEN_ROLE"));
            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, ADMIN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"source\":\"fixture\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("downloading"));
            mvc.perform(post("/api/ffmpeg/download").requestAttr(CurrentUser.ATTRIBUTE, MEMBER)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"source\":\"fixture\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/ffmpeg/cancel").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("cancelled"));
            mvc.perform(post("/api/ffmpeg/cancel").requestAttr(CurrentUser.ATTRIBUTE, MEMBER))
                    .andExpect(status().isForbidden());

            // 再次切换：旧入口立即重新拦截，避免回滚/重切后设置接口被误伤。
            context.getBean(CutoverSwitch.class).set(true);
            mvc.perform(post("/api/ffmpeg/execute"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("LEGACY_STORAGE_DISABLED"));
            mvc.perform(get("/api/assets/list"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.data.code").value("LEGACY_STORAGE_DISABLED"));
            mvc.perform(get("/api/ffmpeg/status").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/ffmpeg/progress").requestAttr(CurrentUser.ATTRIBUTE, ADMIN))
                    .andExpect(status().isOk());
        }
    }

    private static AnnotationConfigWebApplicationContext openContext(boolean cutover) {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(MvcConfiguration.class);
        context.refresh();
        context.getBean(CutoverSwitch.class).set(cutover);
        return context;
    }

    private static FfmpegModels.Status statusFixture() {
        return new FfmpegModels.Status(
                true,
                "win32",
                "x64",
                "win32-x64",
                true,
                "C:\\TakeOne\\data\\ffmpeg\\win32-x64",
                "6.1.1",
                List.of(new FfmpegModels.Source("npmmirror", "阿里镜像（推荐）", "国内下载源", true,
                        "https://npmmirror.com/")),
                new FfmpegModels.Config("auto", "npmmirror"),
                Map.of(
                        "ffmpeg", new FfmpegModels.ToolBinary("C:\\TakeOne\\data\\ffmpeg\\win32-x64\\ffmpeg.exe",
                                "download", "ffmpeg version 6.1.1", null),
                        "ffprobe", new FfmpegModels.ToolBinary("C:\\TakeOne\\data\\ffmpeg\\win32-x64\\ffprobe.exe",
                                "download", "ffprobe version 6.1.1", null)),
                DownloadState.idle());
    }

    static final class CutoverSwitch {
        private final AtomicBoolean disabled = new AtomicBoolean(true);

        boolean enabled() {
            return disabled.get();
        }

        void set(boolean value) {
            disabled.set(value);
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
        CutoverSwitch cutoverSwitch() {
            return new CutoverSwitch();
        }

        @Bean
        LegacyStorageMigrationService legacyStorageMigrationService(CutoverSwitch cutoverSwitch) {
            return new StubMigrationService(cutoverSwitch);
        }

        @Bean
        StubFfmpegInstallService ffmpegInstallService() {
            return new StubFfmpegInstallService();
        }
    }

    /** 不依赖 Mockito/ByteBuddy 代理（受限 JDK 环境无法自附加）的轻量测试替身。 */
    static final class StubMigrationService extends LegacyStorageMigrationService {
        private final CutoverSwitch cutoverSwitch;

        StubMigrationService(CutoverSwitch cutoverSwitch) {
            super(null, null, null, null, null, null, null, new ObjectMapper(), ".");
            this.cutoverSwitch = cutoverSwitch;
        }

        @Override
        public boolean legacyEndpointsDisabled() {
            return cutoverSwitch.enabled();
        }
    }

    static final class StubFfmpegInstallService extends FfmpegInstallService {
        final List<String> downloadSources = new ArrayList<>();
        int cancelCalls;

        StubFfmpegInstallService() {
            super(null, null, "auto");
        }

        @Override
        public FfmpegModels.Status status() {
            return statusFixture();
        }

        @Override
        public boolean ready() {
            return true;
        }

        @Override
        public DownloadState progress() {
            return DownloadState.idle();
        }

        @Override
        public synchronized DownloadState download(String sourceId) {
            downloadSources.add(sourceId);
            return new DownloadState("downloading", "ffmpeg", 512L, 1024L, null);
        }

        @Override
        public synchronized DownloadState cancel() {
            cancelCalls++;
            return new DownloadState("cancelled", null, 0L, null, null);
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
