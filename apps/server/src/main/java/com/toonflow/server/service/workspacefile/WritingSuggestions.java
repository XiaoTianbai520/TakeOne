package com.toonflow.server.service.workspacefile;

import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.WritingModel;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccessService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 在正文和原件读取事务外等待模型，仅返回带原始绑定的替换建议。 */
@Service
public class WritingSuggestions {
    private final CanvasTextService texts;
    private final AgentModelFactory models;
    private final WorkspaceFileService files;
    private final ProjectAccessService projects;

    public WritingSuggestions(CanvasTextService texts, AgentModelFactory models, WorkspaceFileService files,
                              ProjectAccessService projects) {
        this.projects = projects;
        this.files = files;
        this.texts = texts;
        this.models = models;
    }

    public record Preview(String prompt, String text, List<CanvasTextService.MediaEntry> media) {}

    public Preview preview(TextSource.Suggest request, long user) throws IOException {
        var input = read(request, user, resolve(request, user));
        return new Preview(input.prompt(), input.text(), input.media().stream()
                .map(CanvasTextService.WritingReference::entry).toList());
    }

    private WritingModel resolve(TextSource.Suggest request, long user) {
        if (!(request.source() instanceof TextSource.Node node)) throw TextSource.invalid();
        projects.authorizeCanvas(node.canvas().projectId(), user);
        if (CanvasInput.blankWritingText(request.prompt())) throw TextSource.invalid();
        return models.resolveWriting(user, request.providerId(), request.modelId());
    }

    private CanvasTextService.WritingInput read(TextSource.Suggest request, long user, WritingModel model) throws IOException {
        try {
            return texts.writingInput(request, user, model.inputs());
        } catch (BusinessException failure) {
            throw accessError(failure);
        }
    }

    // 初次验权与成员加锁之间仍可能撤权。对外只给出写作契约的拒绝码。
    private BusinessException accessError(BusinessException failure) {
        return failure.getStatus() == 403
                ? new BusinessException(403, "无项目访问权限", Map.of("code", "ACCESS_DENIED")) : failure;
    }

    public TextSource.Read suggest(TextSource.Suggest request, long user) throws IOException {
        var selected = resolve(request, user);
        var input = read(request, user, selected);
        var canvas = input.source().canvas();
        var media = new ArrayList<WritingModel.Original>();
        for (var ref : input.media()) {
            try {
                var bytes = files.writingOriginal(canvas, user, ref);
                media.add(new WritingModel.Original(ref.mimeType(), Base64.getEncoder().encodeToString(bytes)));
            } catch (BusinessException failure) {
                throw accessError(failure);
            }
        }
        String content = "写作要求\n" + input.prompt() + "\n指定正文\n" + input.text();
        String output;
        try {
            output = selected.writer().write(content, media, WorkspaceFileService.MAX_SNAPSHOT_BYTES,
                    () -> projects.authorizeCanvas(canvas.projectId(), user));
        } catch (BusinessException denied) {
            throw denied;
        } catch (RuntimeException failed) {
            throw new BusinessException(502, "写作模型未能完成，请检查模型后重试", Map.of("code", "MODEL_FAILED"));
        }
        projects.authorizeCanvas(canvas.projectId(), user);
        if (CanvasInput.blankWritingText(output)) throw new BusinessException(502, "模型未返回正文", Map.of("code", "MODEL_FAILED"));
        return new TextSource.Read(input.source(), output);
    }
}
