package com.toonflow.server.controller.ffmpeg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.auth.CurrentUserContext;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.auth.SessionService;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.ffmpeg.FfmpegTask;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectRole;
import com.toonflow.server.service.workspacefile.FileListing;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class FfmpegExecuteControllerTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revokedSessionCannotWriteLateOutputEvenWhenAbortHappenedOnAnotherServer(boolean localAbort)
            throws Exception {
        var streams = new UserStreamRegistry();
        var files = mock(WorkspaceFileService.class);
        var projects = mock(WorkspaceGuard.class);
        var sessions = mock(SessionService.class);
        var execution = mock(FfmpegExecuteService.class);
        var json = new ObjectMapper();
        var controller = new FfmpegExecuteController(files, mock(FfmpegPathGuard.class), execution, json,
                projects, streams, sessions);
        var http = new MockHttpServletRequest();
        var user = new CurrentUser(27L, "editor", "Editor", "user", "test-session");
        var task = new FfmpegTask("task");
        var revoked = new AtomicBoolean();
        var ready = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(projects.requireProject(15L, http)).thenReturn(new ProjectAccess(15L, "clip", 27L, ProjectRole.EDITOR, false));
        when(files.list(15L, "", true, 27L)).thenReturn(new FileListing(15L, true, List.of()));
        when(execution.register(anyString())).thenReturn(task);
        when(execution.requireTools()).thenReturn(new FfmpegToolLocator.Tools(Path.of("ffmpeg"), Path.of("ffprobe")));
        doAnswer(call -> {
            if (revoked.get()) throw new BusinessException(401, "会话已吊销", null);
            return null;
        }).when(sessions).requireActiveSession(user);
        doAnswer(call -> {
            Path root = call.getArgument(0);
            Files.writeString(root.resolve("late.mp4"), "result");
            ready.countDown();
            if (!finish.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("等待吊销超时");
            FfmpegExecuteService.Sink sink = call.getArgument(5);
            sink.send("end", List.of());
            return null;
        }).when(execution).execute(any(), any(), any(), any(), any(), any());
        CurrentUserContext.set(user);
        try {
            controller.execute(json.readTree("""
                    {"requestId":"00000000-0000-4000-8000-000000000000","projectId":15,
                     "options":{},"calls":[],"operation":{"method":"save","args":["late.mp4"]}}
                    """), new MockHttpServletResponse(), http);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            if (localAbort) {
                assertThat(streams.abortAll(user.id())).isOne();
                assertThat(task.isCancelled()).isTrue();
            } else {
                revoked.set(true);
            }
            finish.countDown();
            assertThat(task.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(streams.activeCount(user.id())).isZero();
            verify(files).list(15L, "", true, 27L);
            verifyNoMoreInteractions(files);
        } finally {
            finish.countDown();
            CurrentUserContext.clear();
            controller.shutdown();
        }
    }
}
