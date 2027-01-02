package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.objenesis.ObjenesisStd;

/** The tool registry is the public capability boundary exposed to the model. */
class AgentAssetToolAuthorizationTest {

    private static final ObjenesisStd OBJENESIS = new ObjenesisStd();

    @Test
    void ordinaryAssistantToolCatalogOffersOnlySkillReading() {
        var assembler = newAssembler();
        var context = AgentToolContext.builder(1, "logical://project/2/workspace")
                .projectId(2L).readOnly(false).build();
        var tool = assembler.assemble(context).getTool("skillOperator");
        assertThat(tool.getDescription()).contains("list", "read").doesNotContain("create", "update");
        assertThat(tool.getParameters().toString()).doesNotContain("create", "update", "content");
    }

    @Test
    void projectToolsDeliverCanvasTextWithoutAnyStandaloneFileTools() {
        var assembler = newAssembler();
        var context = AgentToolContext.builder(1, "logical://project/2/workspace")
                .projectId(2L).initialCanvasId("scene.json").build();
        assertThat(assembler.assemble(context).getToolNames())
                .contains("readCanvasText", "writeCanvasText")
                .doesNotContain("read", "write", "edit", "ls");
    }

    @Test
    void assistantCannotSelectOrManageOffCanvasAssets() {
        AgentToolkitAssembler assembler = newAssembler();
        assertThatThrownBy(() -> Class.forName("com.toonflow.server.agent.tools.AssetToolkit"))
                .as("退休的旧个人目录素材工具类不得重新出现在运行时 classpath")
                .isInstanceOf(ClassNotFoundException.class);

        AgentToolContext context = AgentToolContext.builder(1, "logical://project/2/workspace")
                .projectId(2L).initialCanvasId("scene.json")
                .canvasSession(dummy(CanvasCallBridge.CanvasSession.class)).readOnly(false).build();
        String[] outsideCanvas = {"searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset",
                "copyLibraryAssetToProject", "deleteLibraryAsset", "assetOperator", "placeCanvasMedia",
                "downloadImage", "ffmpeg", "ffprobe"};
        assertThat(assembler.assemble(context).getToolNames())
                .contains("draftScript", "listMediaModels", "skillOperator").doesNotContain("draftStoryboard")
                .doesNotContain("generateImage", "generateAudio", "generateVideo", "generateMediaBatch",
                        "generateStoryboard", "composeVideo", "subAgent", "runPipeline", "memoryOperator", "memory", "arrangeStoryboard")
                .doesNotContain(outsideCanvas);
    }

    @Test
    void builtInSkillDocsOnlyReferenceConfirmedLibraryTools() throws Exception {
        Path repoRoot = findRepoRoot();
        List<String> offenders = new ArrayList<>();
        for (String packageDir : List.of("packages/skills")) {
            Path root = repoRoot.resolve(packageDir);
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                files.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".md") || path.toString().endsWith(".json"))
                        .forEach(path -> {
                            try {
                                String content = Files.readString(path, StandardCharsets.UTF_8);
                                if (content.contains("assetOperator") || content.contains("AssetToolkit")
                                        || content.contains("searchLibraryAssets") || content.contains("placeCanvasMedia")) {
                                    offenders.add(repoRoot.relativize(path).toString().replace('\\', '/'));
                                }
                            } catch (IOException exception) {
                                throw new UncheckedIOException(exception);
                            }
                        });
            }
        }
        assertThat(offenders).as("内置技能文档不得再引导调用旧个人目录素材工具").isEmpty();

    }

    @Test
    void workflowGuidesTeachTheCurrentCanvasAndConversationContract() throws Exception {
        Path root = findRepoRoot().resolve("packages/skills");
        for (String name : List.of("canvas/SKILL.md", "workflow/SKILL.md", "workflow/references/canvasExecution.md",
                "workflow/references/ffmpegAssembly.md", "workflow/references/stateAndDelivery.md",
                "workflow/references/localComfyWorkflow.md", "canvas/references/videoProduction.md")) {
            String guidance = Files.readString(root.resolve(name));
            assertThat(guidance).as(name).doesNotContain("productionState.md", "production-state.md",
                    "文档工作台", "项目文件", "状态文件", "剩余次数", "追加次数", "自主任务", "自主模式", "需审批", "审批模式",
                    "`read({path})`", "`write`", "`clipsJson`", "`audioJson`");
        }
        assertThat(Files.readString(root.resolve("workflow/references/assets.md")))
                .contains("手动添加到当前画布").doesNotContain("可访问的素材库", "引用素材库里的图片");
        assertThat(Files.readString(root.resolve("workflow/SKILL.md"))).contains(
                "draftStoryboard", "arrangeStoryboard", "readCanvasText", "writeCanvasText")
                .doesNotContain("generateStoryboard", "generateMediaBatch", "subAgent");
        assertThat(Files.readString(root.resolve("workflow/references/ffmpegAssembly.md")))
                .contains("拼接", "裁剪").doesNotContain("composeVideo");
    }

    private static AgentToolkitAssembler newAssembler() {
        return new AgentToolkitAssembler(
                dummy(WorkspaceFileService.class),
                dummy(com.toonflow.server.service.workspacefile.CanvasTextService.class),
                dummy(com.toonflow.server.service.workspace.ProjectAccessService.class),
                org.mockito.Mockito.mock(SkillService.class),
                dummy(DeclarativeMediaProviderEngine.class),
                new ObjectMapper());
    }

    private static <T> T dummy(Class<T> type) {
        return OBJENESIS.newInstance(type);
    }

    private static Path findRepoRoot() {
        Path directory = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && directory != null; depth++, directory = directory.getParent()) {
            if (Files.isDirectory(directory.resolve("packages/skills"))
                    && Files.isDirectory(directory.resolve("apps/server"))) {
                return directory;
            }
        }
        throw new AssertionError("无法定位仓库根目录，当前目录：" + Path.of("").toAbsolutePath());
    }
}
