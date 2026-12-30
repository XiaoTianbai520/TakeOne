package com.toonflow.server.agent.runtime;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 只接收已授权的当次写作快照，调用方不能获取供应商密钥。 */
public record WritingModel(Set<String> inputs, Writer writer) {
    static final String INSTRUCTIONS = "按写作要求创作或改写指定正文。仅返回用于替换的正文，不加说明。";
    static final Duration TIMEOUT = Duration.ofMinutes(5);

    public record Original(String mimeType, String base64) {}

    public interface Writer {
        String write(String text, List<Original> media, int limit, Runnable beforeSend);
    }

    static WritingModel chat(Set<String> inputs, Model model, int maxTokens) {
        return new WritingModel(inputs, (text, media, limit, beforeSend) -> {
            var content = new ArrayList<ContentBlock>();
            content.add(TextBlock.builder().text(text).build());
            for (var file : media) {
                var source = Base64Source.builder().mediaType(file.mimeType()).data(file.base64()).build();
                content.add(file.mimeType().startsWith("image/") ? ImageBlock.builder().source(source).build()
                        : VideoBlock.builder().source(source).build());
            }
            var messages = List.of(
                    Msg.builder().role(MsgRole.SYSTEM).name("system").textContent(INSTRUCTIONS).build(),
                    Msg.builder().role(MsgRole.USER).name("user").content(content).build());
            var options = GenerateOptions.builder().stream(true).maxTokens(maxTokens).build();
            var output = new StringBuilder();
            beforeSend.run();
            model.stream(messages, List.of(), options).doOnNext(chunk -> {
                if (chunk.getContent() == null) return;
                for (var block : chunk.getContent()) {
                    if (block instanceof TextBlock part && part.getText() != null) output.append(part.getText());
                }
                if (output.length() > limit) throw new IllegalStateException();
            }).blockLast(TIMEOUT);
            return output.toString();
        });
    }
}
