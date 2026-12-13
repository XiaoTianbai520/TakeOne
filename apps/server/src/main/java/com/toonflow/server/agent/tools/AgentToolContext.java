package com.toonflow.server.agent.tools;

import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import java.util.function.Supplier;

/**
 * 单次 Agent 执行会话的工具运行上下文（Spec §5）：
 * 统一通过 userId + projectId 逻辑寻址，不再强制依赖物理 workspaceDir。
 */
public record AgentToolContext(
        long userId,
        Long projectId,
        String workspaceDir,
        boolean readOnly,
        boolean memoryEnabled,
        String initialCanvasId,
        CanvasCallBridge.CanvasSession canvasSession,
        UserQuestionBridge.QuestionSession questionSession,
        Supplier<String> activeToolCallIdSupplier
) {
    public AgentToolContext(
            long userId,
            Long projectId,
            String workspaceDir,
            boolean readOnly,
            boolean memoryEnabled,
            String initialCanvasId,
            CanvasCallBridge.CanvasSession canvasSession,
            UserQuestionBridge.QuestionSession questionSession
    ) {
        this(userId, projectId, workspaceDir, readOnly, memoryEnabled, initialCanvasId,
                canvasSession, questionSession, null);
    }

    public AgentToolContext {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正整数");
        }
        workspaceDir = workspaceDir == null ? "" : workspaceDir;
    }

    public long requireProjectId() {
        if (projectId == null || projectId <= 0) {
            throw new IllegalStateException("当前会话缺少有效的 projectId");
        }
        return projectId;
    }

    public String userIdString() {
        return Long.toString(userId);
    }

    public static Builder builder(long userId, long projectId) {
        return new Builder(userId, projectId, "");
    }

    public static Builder builder(long userId, String workspaceDir) {
        return new Builder(userId, null, workspaceDir == null ? "" : workspaceDir);
    }

    public static final class Builder {
        private final long userId;
        private final String workspaceDir;
        private Long projectId;
        private boolean readOnly;
        private boolean memoryEnabled = true;
        private String initialCanvasId;
        private CanvasCallBridge.CanvasSession canvasSession;
        private UserQuestionBridge.QuestionSession questionSession;
        private Supplier<String> activeToolCallIdSupplier;

        private Builder(long userId, Long projectId, String workspaceDir) {
            this.userId = userId;
            this.projectId = projectId;
            this.workspaceDir = workspaceDir == null ? "" : workspaceDir;
        }

        public Builder projectId(Long projectId) {
            this.projectId = projectId;
            return this;
        }

        public Builder readOnly(boolean readOnly) {
            this.readOnly = readOnly;
            return this;
        }

        public Builder memoryEnabled(boolean memoryEnabled) {
            this.memoryEnabled = memoryEnabled;
            return this;
        }

        public Builder initialCanvasId(String initialCanvasId) {
            this.initialCanvasId = initialCanvasId;
            return this;
        }

        public Builder canvasSession(CanvasCallBridge.CanvasSession canvasSession) {
            this.canvasSession = canvasSession;
            return this;
        }

        public Builder questionSession(UserQuestionBridge.QuestionSession questionSession) {
            this.questionSession = questionSession;
            return this;
        }

        public Builder activeToolCallIdSupplier(Supplier<String> activeToolCallIdSupplier) {
            this.activeToolCallIdSupplier = activeToolCallIdSupplier;
            return this;
        }

        public AgentToolContext build() {
            return new AgentToolContext(
                    userId,
                    projectId,
                    workspaceDir,
                    readOnly,
                    memoryEnabled,
                    initialCanvasId,
                    canvasSession,
                    questionSession,
                    activeToolCallIdSupplier
            );
        }
    }
}
