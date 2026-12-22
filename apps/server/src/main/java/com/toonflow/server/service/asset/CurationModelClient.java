package com.toonflow.server.service.asset;

/**
 * #36 受控模型调用边界：只有经服务端授权记录校验后才可被调用。
 * 测试通过本地 HTTP 供应商桩验证真实请求参数与调用次数，生产复用创作者自己的模型配置，不发任何平台内置付费请求。
 */
public interface CurationModelClient {
    record ModelCall(String baseUrl, String protocol, String apiKey, String modelId, String systemPrompt,
            String userPrompt, int maxOutputTokens, long timeoutMs) {
    }

    /** 返回模型文本内容（预期为 JSON 文本）。 */
    String complete(ModelCall call) throws ProviderTimeoutException, ProviderFailureException;

    class ProviderTimeoutException extends RuntimeException {
        public ProviderTimeoutException(String message) {
            super(message);
        }

        public ProviderTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    class ProviderFailureException extends RuntimeException {
        public ProviderFailureException(String message) {
            super(message);
        }

        public ProviderFailureException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
