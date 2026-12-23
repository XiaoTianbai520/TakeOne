package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 生成产物参数及上游工作流共用的服务端脱敏规则。 */
final class GeneratedContentSanitizer {
    private static final int MAX_STRING_LENGTH = 2000;
    private static final int MAX_ARRAY_ELEMENTS = 32;
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "apikey", "apikeys", "apikeyid", "authorization", "auth", "cookie", "setcookie", "token", "accesstoken",
            "refreshtoken", "idtoken", "session", "sessionid", "secret", "clientsecret", "secretkey", "accesskey",
            "accesskeyid", "privatekey", "password", "passwd", "pwd", "credential", "credentials", "signature",
            "sign", "xamzsignature", "xamzcredential", "xamzsecuritytoken", "presignedurl", "signedurl", "tempurl",
            "downloadurl", "url", "uri", "imageurl", "videourl", "audiourl", "fileurl", "outputurl", "callbackurl",
            "webhook", "endpoint", "headers", "cost", "costs", "price", "fee", "fees", "billing", "usage",
            "balance", "credit", "credits", "quota", "externalcost", "amount");

    private GeneratedContentSanitizer() {
    }

    static JsonNode sanitize(ObjectMapper mapper, JsonNode node, int maxDepth, String path, ArrayNode redactions) {
        return sanitize(mapper, node, maxDepth, 0, path, redactions);
    }

    private static JsonNode sanitize(ObjectMapper mapper, JsonNode node, int maxDepth, int depth, String path,
            ArrayNode redactions) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (depth > maxDepth) {
            redact(redactions, path, "嵌套层级超出可保存上限");
            return null;
        }
        if (node.isObject()) {
            ObjectNode result = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey();
                String childPath = path.isEmpty() ? key : path + "." + key;
                if (isSensitiveKey(key)) {
                    redact(redactions, childPath, "凭据、令牌、认证头或临时地址字段不可保存");
                    continue;
                }
                JsonNode value = sanitize(mapper, field.getValue(), maxDepth, depth + 1, childPath, redactions);
                if (value != null) {
                    result.set(key, value);
                }
            }
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = mapper.createArrayNode();
            for (int i = 0; i < node.size(); i++) {
                String childPath = path + "[" + i + "]";
                if (result.size() >= MAX_ARRAY_ELEMENTS) {
                    if (redactions == null) {
                        break;
                    }
                    redact(redactions, childPath, "数组元素超出可保存上限");
                    continue;
                }
                JsonNode value = sanitize(mapper, node.get(i), maxDepth, depth + 1, childPath, redactions);
                if (value != null) {
                    result.add(value);
                }
            }
            return result;
        }
        if (node.isTextual()) {
            String text = node.textValue();
            String normalized = text.trim();
            String lower = normalized.toLowerCase(Locale.ROOT);
            // 先检查完整值再截断，防止签名字段恰好位于截断位置之后。
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:")
                    || lower.startsWith("blob:") || lower.startsWith("s3:") || lower.startsWith("oss:")
                    || lower.startsWith("file:") || lower.contains("x-amz-signature")
                    || lower.contains("awsaccesskeyid") || lower.contains("x-amz-credential")
                    || lower.contains("x-amz-security-token")) {
                redact(redactions, path, "临时地址或外部链接不可保存");
                return null;
            }
            if (normalized.matches("(?s)^[A-Za-z]:[\\\\/].*") || normalized.startsWith("\\\\")
                    || lower.matches("(?s)^/(?:users|home|var|tmp|opt|mnt|etc)/.*")) {
                redact(redactions, path, "本地绝对路径不可保存");
                return null;
            }
            return mapper.getNodeFactory().textNode(text.length() > MAX_STRING_LENGTH
                    ? text.substring(0, MAX_STRING_LENGTH) : text);
        }
        return node.isNumber() || node.isBoolean() ? node : null;
    }

    static void redact(ArrayNode redactions, String path, String reason) {
        if (redactions != null) {
            ObjectNode item = redactions.addObject();
            item.put("path", path);
            item.put("reason", reason);
        }
    }

    private static boolean isSensitiveKey(String rawKey) {
        if (rawKey == null) {
            return true;
        }
        String lowerRaw = rawKey.toLowerCase(Locale.ROOT).trim();
        String key = lowerRaw.replace("_", "").replace("-", "");
        return lowerRaw.startsWith("x-") || key.isEmpty() || SENSITIVE_KEYS.contains(key)
                || key.contains("secret") || key.contains("password") || key.contains("token") || key.contains("apikey")
                || key.contains("credential") || key.contains("signature") || key.contains("authorization")
                || key.contains("cookie");
    }
}
