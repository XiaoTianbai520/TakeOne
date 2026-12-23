package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.AgentRuntimeClient;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Toolkit;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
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
    void mainAndSpecialistAssistantsOnlyExposeAuthorizedLibraryTools() throws Exception {
        AgentToolkitAssembler assembler = newAssembler();
        assertThatThrownBy(() -> Class.forName("com.toonflow.server.agent.tools.AssetToolkit"))
                .as("退休的旧个人目录素材工具类不得重新出现在运行时 classpath")
                .isInstanceOf(ClassNotFoundException.class);

        AgentToolContext context = AgentToolContext.builder(1, "logical://project/2/workspace")
                .projectId(2L).readOnly(false).build();
        assertThat(assembler.assemble(context).getToolNames())
                .contains("searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset",
                        "copyLibraryAssetToProject", "deleteLibraryAsset")
                .doesNotContain("assetOperator");
        for (SpecialistRole role : SpecialistRole.values()) {
            Toolkit toolkit = assembler.assembleForRole(context, List.of(), role, null);
            assertThat(toolkit.getToolNames())
                    .as("角色 %s 的工具清单", role)
                    .contains("searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset",
                            "copyLibraryAssetToProject", "deleteLibraryAsset")
                    .doesNotContain("assetOperator");
        }
    }

    @Test
    void builtInSkillDocsOnlyReferenceConfirmedLibraryTools() throws Exception {
        Path repoRoot = findRepoRoot();
        List<String> offenders = new ArrayList<>();
        for (String packageDir : List.of("packages/optionalSkills", "packages/skills")) {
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
                                if (content.contains("assetOperator") || content.contains("AssetToolkit")) {
                                    offenders.add(repoRoot.relativize(path).toString().replace('\\', '/'));
                                }
                            } catch (IOException exception) {
                                throw new UncheckedIOException(exception);
                            }
                        });
            }
        }
        assertThat(offenders).as("内置技能文档不得再引导调用旧个人目录素材工具").isEmpty();

        String canvasOperations = Files.readString(
                repoRoot.resolve("packages/optionalSkills/v118workflow/references/canvasOperations.md"),
                StandardCharsets.UTF_8);
        assertThat(canvasOperations)
                .contains("searchLibraryAssets")
                .contains("copyLibraryAssetToProject")
                .contains("取得确认")
                .doesNotContain("assetOperator");
    }

    private static AgentToolkitAssembler newAssembler() {
        return new AgentToolkitAssembler(
                dummy(WorkspaceFileService.class),
                dummy(AssetLibraryService.class),
                dummy(CompositionService.class),
                dummy(FfmpegExecuteService.class),
                dummy(FfmpegPathGuard.class),
                dummy(SkillService.class),
                memoryMapper(),
                dummy(DeclarativeMediaProviderEngine.class),
                dummy(MediaTaskService.class),
                dummy(AgentRuntimeClient.class),
                dummy(PathSandbox.class),
                new ObjectMapper(),
                "java");
    }

    private static <T> T dummy(Class<T> type) {
        return OBJENESIS.newInstance(type);
    }

    private static AgentMemoryMapper memoryMapper() {
        return (AgentMemoryMapper) Proxy.newProxyInstance(
                AgentMemoryMapper.class.getClassLoader(),
                new Class<?>[] {AgentMemoryMapper.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == (args == null ? null : args[0]);
                            case "toString" -> "AgentMemoryMapperTestStub";
                            default -> null;
                        };
                    }
                    return null;
                });
    }

    private static Path findRepoRoot() {
        Path directory = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && directory != null; depth++, directory = directory.getParent()) {
            if (Files.isDirectory(directory.resolve("packages/optionalSkills"))
                    && Files.isDirectory(directory.resolve("apps/server"))) {
                return directory;
            }
        }
        throw new AssertionError("无法定位仓库根目录，当前目录：" + Path.of("").toAbsolutePath());
    }
}
