package com.toonflow.server.agent.tools;

import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * 单次 Agent 执行会话的工具运行上下文：封装用户身份、项目 ID、工作区路径、权限只读标记及反向 RPC 会话句柄。
 * 每个 Toolkit 在构造时绑定该上下文，确保多用户与多工作区严格隔离。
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
        Supplier<String> activeToolCallIdSupplier,
        AssetSearchScope searchGrant,
        ConversationPolicy policy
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
                canvasSession, questionSession, null, AssetSearchScope.NONE, new ConversationPolicy(() -> "required"));
    }

    public AgentToolContext {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正整数");
        }
        if (workspaceDir == null || workspaceDir.isBlank()) {
            throw new IllegalArgumentException("workspaceDir 不能为空");
        }
    }

    public AssistantAssetSearch.Task searchTask() {
        return new AssistantAssetSearch.Task(userId, projectId, initialCanvasId, null, searchGrant);
    }

    public String userIdString() {
        return Long.toString(userId);
    }

    public static Builder builder(long userId, String workspaceDir) {
        return new Builder(userId, workspaceDir);
    }

    public static final class Builder {
        private final long userId;
        private final String workspaceDir;
        private Long projectId;
        private boolean readOnly;
        private boolean memoryEnabled = true;
        private String initialCanvasId;
        private AssetSearchScope searchGrant = AssetSearchScope.NONE;
        private ConversationPolicy policy = new ConversationPolicy(() -> "required");

        public Builder policy(ConversationPolicy policy) {
            this.policy = Objects.requireNonNull(policy);
            return this;
        }

        public Builder searchGrant(AssetSearchScope grant) {
            this.searchGrant = Objects.requireNonNull(grant);
            return this;
        }
        private CanvasCallBridge.CanvasSession canvasSession;
        private UserQuestionBridge.QuestionSession questionSession;
        private Supplier<String> activeToolCallIdSupplier;

        private Builder(long userId, String workspaceDir) {
            this.userId = userId;
            this.workspaceDir = Objects.requireNonNull(workspaceDir, "workspaceDir 不能为空");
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
                    activeToolCallIdSupplier,
                    searchGrant,
                    policy
            );
        }
    }
}
