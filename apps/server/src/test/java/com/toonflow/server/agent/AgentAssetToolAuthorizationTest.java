package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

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
import org.junit.jupiter.api.Test;

/** The tool registry is the public capability boundary exposed to the model. */
class AgentAssetToolAuthorizationTest {

    @Test
    void mainAndSpecialistAssistantsOnlyExposeAuthorizedLibraryTools() {
        AgentToolkitAssembler assembler = new AgentToolkitAssembler(
                mock(WorkspaceFileService.class),
                mock(AssetLibraryService.class), mock(CompositionService.class),
                mock(FfmpegExecuteService.class), mock(FfmpegPathGuard.class), mock(SkillService.class),
                mock(AgentMemoryMapper.class), mock(DeclarativeMediaProviderEngine.class),
                mock(MediaTaskService.class), mock(AgentRuntimeClient.class), mock(PathSandbox.class),
                new ObjectMapper(), "java");
        AgentToolContext context = AgentToolContext.builder(1, "logical://project/2/workspace")
                .projectId(2L).build();

        assertThat(assembler.assemble(context).getToolNames())
                .contains("searchLibraryAssets", "copyLibraryAssetToProject", "deleteLibraryAsset")
                .doesNotContain("assetOperator");
        for (SpecialistRole role : SpecialistRole.values()) {
            assertThat(assembler.assembleForRole(context, java.util.List.of(), role, null).getToolNames())
                    .contains("searchLibraryAssets", "copyLibraryAssetToProject", "deleteLibraryAsset")
                    .doesNotContain("assetOperator");
        }
    }
}
