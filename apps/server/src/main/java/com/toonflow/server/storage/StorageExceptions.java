package com.toonflow.server.storage;

/**
 * 存储层异常（与 HTTP 语义解耦，由调用方翻译成 BusinessException）。
 *
 * <p>异常 message 只允许包含固定的内部错误码，绝不携带 SDK 原文或凭据，
 * 避免签名 URL、AccessKey 等内容进入日志或 API 响应。</p>
 */
public class StorageExceptions {
    private StorageExceptions() {
    }

    /** 存储未配置或底层 S3 调用失败。 */
    public static class StorageUnavailableException extends RuntimeException {
        private final String code;

        public StorageUnavailableException(String code) {
            super(code);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** 对象不存在。 */
    public static class StorageObjectNotFoundException extends RuntimeException {
        public StorageObjectNotFoundException() {
            super("OBJECT_NOT_FOUND");
        }
    }

    /** Range 越界或对象长度不足。 */
    public static class StorageRangeNotSatisfiableException extends RuntimeException {
        public StorageRangeNotSatisfiableException() {
            super("OBJECT_RANGE_NOT_SATISFIABLE");
        }
    }

    /** 读取超过调用方给定的最大字节数。 */
    public static class StorageObjectTooLargeException extends RuntimeException {
        public StorageObjectTooLargeException() {
            super("OBJECT_TOO_LARGE");
        }
    }
}
