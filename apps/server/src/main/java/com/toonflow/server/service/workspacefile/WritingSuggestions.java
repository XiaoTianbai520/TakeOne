package com.toonflow.server.service.workspacefile;

import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.common.BusinessException;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 在正文读取事务外等待模型，仅返回带原始绑定的替换建议。 */
@Service
public class WritingSuggestions {
    private final CanvasTextService texts;
    private final AgentModelFactory models;
    private final com.toonflow.server.service.workspace.ProjectAccessService projects;

    public WritingSuggestions(CanvasTextService texts, AgentModelFactory models,
                              com.toonflow.server.service.workspace.ProjectAccessService projects) {
        this.projects = projects;
        this.texts = texts;
        this.models = models;
    }

    public TextSource.Read suggest(TextSource.Suggest request, long user) throws IOException {
        if (request.prompt() == null || request.prompt().isBlank()) throw TextSource.invalid();
        var input = texts.writingInput(request, user);
        var model = models.resolve(user, request.providerId(), request.modelId());
        var messages = List.of(
                Msg.builder().role(MsgRole.SYSTEM).name("system")
                        .textContent("按写作要求创作或改写指定正文。仅返回用于替换的正文，不加说明。").build(),
                Msg.builder().role(MsgRole.USER).name("user")
                        .textContent("写作要求\n" + input.prompt() + "\n指定正文\n" + input.text()).build());
        var options = GenerateOptions.builder().stream(true).maxTokens(model.maxOutputTokens()).build();
        var output = new StringBuilder();
        try {
            model.chatModel().stream(messages, List.of(), options).doOnNext(chunk -> {
                if (chunk.getContent() == null) return;
                for (var block : chunk.getContent()) {
                    if (block instanceof TextBlock text && text.getText() != null) output.append(text.getText());
                }
                if (output.length() > WorkspaceFileService.MAX_SNAPSHOT_BYTES) throw new IllegalStateException();
            }).blockLast(Duration.ofMinutes(5));
        } catch (RuntimeException failed) {
            throw new BusinessException(502, "写作模型未能完成，请检查模型后重试", Map.of("code", "MODEL_FAILED"));
        }
        if (output.toString().isBlank()) throw new BusinessException(502, "模型未返回正文", Map.of("code", "MODEL_FAILED"));
        projects.authorizeCanvas(input.source().canvas().projectId(), user);
        return new TextSource.Read(input.source(), output.toString());
    }
}
