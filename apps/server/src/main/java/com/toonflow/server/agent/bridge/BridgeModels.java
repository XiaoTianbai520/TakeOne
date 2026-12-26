package com.toonflow.server.agent.bridge;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/**
 * 画布与用户提问反向 RPC 桥接层的传输模型定义。
 */
public final class BridgeModels {

    private BridgeModels() {
    }

    /** 发送给前端 NDJSON 流的画布调用事件（对应 AgentEvent type="canvasCall"）。 */
    public record CanvasCallEvent(
            String type,
            String callId,
            String name,
            Map<String, Object> args
    ) {
        public static CanvasCallEvent of(String callId, String name, Map<String, Object> args) {
            return new CanvasCallEvent("canvasCall", callId, name, args == null ? Map.of() : args);
        }
    }

    /** 前端通过 /api/agent/canvasResult 回传的结果。 */
    public record CanvasCallResult(
            boolean hasResult,
            Object result,
            String error
    ) {
        public static CanvasCallResult success(Object result) {
            return new CanvasCallResult(true, result, null);
        }

        public static CanvasCallResult failure(String error) {
            return new CanvasCallResult(false, null, (error == null || error.isBlank()) ? "画布调用失败" : error);
        }
    }

    /** 提问表单字段定义（与前端 QuestionField 对齐）。 */
    public record QuestionField(
            String field,
            String title,
            String type,
            Boolean required,
            List<String> options,
            String placeholder
    ) {
    }

    /** 提问请求体（与前端 QuestionRequest 对齐）。 */
    public record QuestionRequest(
            String title,
            String question,
            List<String> options,
            List<QuestionField> fields,
            List<Map<String, Object>> generation
    ) {
        public QuestionRequest(String title, String question, List<String> options, List<QuestionField> fields) {
            this(title, question, options, fields, null);
        }
    }

    /** 发送给前端 NDJSON 流的提问事件（对应 AgentEvent type="question"）。 */
    public record QuestionEvent(
            String type,
            String callId,
            String toolCallId,
            String title,
            String question,
            List<String> options,
            List<QuestionField> fields,
            List<QuestionRequest> questions
    ) {
        public static QuestionEvent of(String callId, String toolCallId, QuestionRequest request) {
            return new QuestionEvent(
                    "question",
                    callId,
                    toolCallId,
                    request.title(),
                    request.question(),
                    request.options(),
                    request.fields(),
                    List.of(request)
            );
        }
    }

    /** 前端通过 /api/agent/answer 回传的回答输入。 */
    public record QuestionAnswerInput(
            String answer,
            Map<String, Object> values,
            Boolean cancelled,
            Boolean skipped
    ) {
    }

    /** 校验与标准化后的提问回答结果（返回给工具调用方及 /api/agent/answer 响应体）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QuestionAnswer(
            String answer,
            Map<String, Object> values,
            Boolean skipped
    ) {
    }

    /** 桥接调用失败异常（超时、取消、前端返回错误、会话结束）。 */
    public static class BridgeCallException extends RuntimeException {
        public BridgeCallException(String message) {
            super(message);
        }

        public BridgeCallException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
