package com.toonflow.server.storage;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 对象键命名规则（契约 §2）。逻辑 key 不含部署前缀；路径分段全部由服务端生成或经过严格校验。
 */
public final class StorageObjectKeys {
    private static final Pattern SAFE_SEGMENT = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    private StorageObjectKeys() {
    }

    public record AssetLocation(String ownerSegment, UUID assetId, long version) {
    }

    public static AssetLocation forAsset(String scope, Long ownerUserId, Long projectId, UUID assetId, long version) {
        if (assetId == null) {
            throw new IllegalArgumentException("assetId 不能为空");
        }
        if (version < 1) {
            throw new IllegalArgumentException("version 必须 >= 1");
        }
        return new AssetLocation(scopeSegment(scope, ownerUserId, projectId), assetId, version);
    }

    public static String assetState(String scope, Long ownerUserId, Long projectId) {
        return scopeSegment(scope, ownerUserId, projectId);
    }

    /** 个人素材全部版本与衍生对象的根前缀：{@code assets/users/{userId}/}。 */
    public static String personalAssetsPrefix(long ownerUserId) {
        return "assets/users/" + requireId(ownerUserId, "ownerUserId") + "/";
    }

    /** 个人技能全部版本与尝试前缀：{@code users/{userId}/skills/}。 */
    public static String personalSkillsPrefix(long ownerUserId) {
        return "users/" + requireId(ownerUserId, "ownerUserId") + "/skills/";
    }

    /** 某上传者全部上传暂存根前缀：{@code staging/{userId}/}。 */
    public static String personalStagingPrefix(long userId) {
        return "staging/" + requireId(userId, "userId") + "/";
    }

    private static String scopeSegment(String scope, Long ownerUserId, Long projectId) {
        if ("personal".equals(scope)) {
            return "users/" + requireId(ownerUserId, "ownerUserId");
        }
        if ("project".equals(scope)) {
            return "projects/" + requireId(projectId, "projectId");
        }
        throw new IllegalArgumentException("scope 只能是 personal 或 project");
    }

    private static long requireId(Long id, String name) {
        if (id == null || id <= 0) {
            throw new IllegalArgumentException(name + " 必须为正整数");
        }
        return id;
    }

    public static String assetObject(String scope, Long ownerUserId, Long projectId, UUID assetId, long version,
            String kind) {
        AssetLocation location = forAsset(scope, ownerUserId, projectId, assetId, version);
        String safeKind = requireKind(kind);
        return "assets/" + location.ownerSegment() + "/" + location.assetId() + "/v" + location.version() + "/"
                + safeKind;
    }

    public static String original(String scope, Long ownerUserId, Long projectId, UUID assetId, long version) {
        return assetObject(scope, ownerUserId, projectId, assetId, version, "original");
    }

    public static String thumbnail(String scope, Long ownerUserId, Long projectId, UUID assetId, long version) {
        return assetObject(scope, ownerUserId, projectId, assetId, version, "thumbnail");
    }

    public static String preview(String scope, Long ownerUserId, Long projectId, UUID assetId, long version) {
        return assetObject(scope, ownerUserId, projectId, assetId, version, "preview");
    }

    /**
     * 主动更新（#26）的一次写入尝试：{@code assets/.../{assetId}/v{revision}/{attemptId}/{kind}}。
     * attemptId 由服务端生成，使并发尝试写入互不覆盖的对象；提交成功后由业务层原子切换指针并清理旧对象。
     */
    public static String assetAttemptObject(String scope, Long ownerUserId, Long projectId, UUID assetId,
            long revision, String attemptId, String kind) {
        AssetLocation location = forAsset(scope, ownerUserId, projectId, assetId, revision);
        requireSegment(attemptId, "attemptId");
        String safeKind = requireKind(kind);
        return "assets/" + location.ownerSegment() + "/" + location.assetId() + "/v" + location.version() + "/"
                + attemptId + "/" + safeKind;
    }

    private static String requireKind(String kind) {
        return switch (kind) {
            case "original", "thumbnail", "preview" -> kind;
            default -> throw new IllegalArgumentException("不支持的素材对象类型");
        };
    }

    /**
     * 上传暂存目录：{@code staging/{userId}/{uploadId}/}。
     * 暂存对象只有 uploader 自己的会话能签发；素材读取接口一律不读取 staging 前缀。
     */
    public static String stagingPrefix(long userId, UUID uploadId) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正整数");
        }
        if (uploadId == null) {
            throw new IllegalArgumentException("uploadId 不能为空");
        }
        return personalStagingPrefix(userId) + uploadId + "/";
    }

    public static String stagingOriginal(long userId, UUID uploadId) {
        return stagingPrefix(userId, uploadId) + "original";
    }

    public static String stagingPart(long userId, UUID uploadId, int partNumber) {
        if (partNumber < 1 || partNumber > 10000) {
            throw new IllegalArgumentException("partNumber 必须在 1..10000");
        }
        return stagingPrefix(userId, uploadId) + "part-" + partNumber;
    }

    /** 工作区逻辑文件（#16/#19/#20 复用）：projects/{projectId}/files/{fileId}/v{revision}/content。 */
    public static String workspaceFile(long projectId, UUID fileId, long revision) {
        if (projectId <= 0) {
            throw new IllegalArgumentException("projectId 必须为正整数");
        }
        if (fileId == null) {
            throw new IllegalArgumentException("fileId 不能为空");
        }
        if (revision < 1) {
            throw new IllegalArgumentException("revision 必须 >= 1");
        }
        return "projects/" + projectId + "/files/" + fileId + "/v" + revision + "/content";
    }

    /**
     * 工作区逻辑文件的一次写入尝试对象（#19）：projects/{projectId}/files/{fileId}/v{revision}/{attemptId}/content。
     *
     * <p>每次写入（含并发同 expectedRevision 的竞争写入）都使用独立 attemptId，保证对象键全局唯一、
     * 不原地覆盖任何已存在对象；只有数据库条件切换成功的那个尝试对象才会成为当前指针。</p>
     */
    public static String workspaceFileAttempt(long projectId, UUID fileId, long revision, UUID attemptId) {
        if (projectId <= 0) {
            throw new IllegalArgumentException("projectId 必须为正整数");
        }
        if (fileId == null) {
            throw new IllegalArgumentException("fileId 不能为空");
        }
        if (revision < 1) {
            throw new IllegalArgumentException("revision 必须 >= 1");
        }
        if (attemptId == null) {
            throw new IllegalArgumentException("attemptId 不能为空");
        }
        return "projects/" + projectId + "/files/" + fileId + "/v" + revision + "/" + attemptId + "/content";
    }

    /** 工作区逻辑文件任意子资源（如缩略图/附件）：path 逐段校验，不允许穿越。 */
    public static String workspaceFileResource(long projectId, UUID fileId, long revision, String resourcePath) {
        baseWorkspace(projectId, fileId, revision);
        return workspaceFile(projectId, fileId, revision) + "/" + safeRelativePath(resourcePath);
    }

    private static String baseWorkspace(long projectId, UUID fileId, long revision) {
        return workspaceFile(projectId, fileId, revision);
    }

    /** 技能资源（#20 复用）：users|projects 作用域 + skills/{skillId}/...。 */
    public static String skillResource(String scope, Long ownerUserId, Long projectId, String skillId,
            String resourcePath) {
        String scopeSegment = scopeSegment(scope, ownerUserId, projectId);
        requireSegment(skillId, "skillId");
        return scopeSegment + "/skills/" + skillId + "/" + safeRelativePath(resourcePath);
    }

    /**
     * 技能对象版本前缀（#20）：{@code users/{uid}|projects/{pid}/skills/{skillId}/v{revision}/}。
     * 每个版本独立前缀，旧版本对象保持不可变，数据库切换清单后新版本生效。
     */
    public static String skillVersionPrefix(String scope, Long ownerUserId, Long projectId, String skillId,
            long revision) {
        String scopeSegment = scopeSegment(scope, ownerUserId, projectId);
        requireSegment(skillId, "skillId");
        if (revision < 1) {
            throw new IllegalArgumentException("revision 必须 >= 1");
        }
        return scopeSegment + "/skills/" + skillId + "/v" + revision + "/";
    }

    /** 技能全部版本前缀（删除技能时整体清理）：{@code users/{uid}|projects/{pid}/skills/{skillId}/}。 */
    public static String skillPrefix(String scope, Long ownerUserId, Long projectId, String skillId) {
        return scopeSegment(scope, ownerUserId, projectId) + "/skills/" + requireSegment(skillId, "skillId") + "/";
    }

    /**
     * 技能文件对象键（#20）：版本前缀 + 编码后的相对路径。相对路径已由服务层校验；
     * 安全分段原样保留，含非安全字符（中文、空格、前导 "x-" 等）的分段编码为 {@code x-<base64url>}，保证键唯一且可逆。
     */
    public static String skillObject(String scope, Long ownerUserId, Long projectId, String skillId, long revision,
            String relativePath) {
        String prefix = skillVersionPrefix(scope, ownerUserId, projectId, skillId, revision);
        return appendSkillPath(prefix, relativePath);
    }

    /**
     * 技能发布尝试前缀（#20 并发安全）：{@code users/{uid}|projects/{pid}/skills/{skillId}/v{revision}-{token}/}。
     * 每次发布使用独立 token，并发发布者不会互相覆盖对象；数据库乐观锁失败的一方只清理自己的尝试前缀。
     */
    public static String skillAttemptPrefix(String scope, Long ownerUserId, Long projectId, String skillId,
            long revision, String attemptToken) {
        if (attemptToken == null || !attemptToken.matches("^[a-f0-9]{8,32}$")) {
            throw new IllegalArgumentException("attemptToken 必须是 8..32 位小写十六进制");
        }
        return skillVersionPrefix(scope, ownerUserId, projectId, skillId, revision) + "a" + attemptToken + "/";
    }

    /** 技能发布尝试内的文件对象键：尝试前缀 + 编码后的相对路径。 */
    public static String skillAttemptObject(String scope, Long ownerUserId, Long projectId, String skillId,
            long revision, String attemptToken, String relativePath) {
        String prefix = skillAttemptPrefix(scope, ownerUserId, projectId, skillId, revision, attemptToken);
        return appendSkillPath(prefix, relativePath);
    }

    /** 合成作业临时对象前缀：{@code compositions/attempts/{jobId}/}，项目删除时按作业登记清理。 */
    public static String compositionAttemptPrefix(String jobId) {
        return "compositions/attempts/" + requireSegment(jobId, "jobId") + "/";
    }

    private static String appendSkillPath(String prefix, String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.startsWith("/") || relativePath.endsWith("/")
                || relativePath.contains("\\") || relativePath.length() > 1024) {
            throw new IllegalArgumentException("技能文件路径非法");
        }
        StringBuilder key = new StringBuilder(prefix);
        String[] parts = relativePath.split("/", -1);
        for (int index = 0; index < parts.length; index++) {
            String part = parts[index];
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("技能文件路径非法");
            }
            if (index > 0) {
                key.append('/');
            }
            if (SAFE_NAME.matcher(part).matches() && !part.startsWith("x-")) {
                key.append(part);
            } else {
                key.append("x-").append(java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(part.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
        return key.toString();
    }

    /** 安全校验单个已生成分段：只允许字母数字、下划线、连字符。 */
    public static String requireSegment(String value, String field) {
        if (value == null || !SAFE_SEGMENT.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " 含非法字符");
        }
        return value;
    }

    /** 校验相对资源路径：每一段只允许安全字符，禁止空段、"."、".." 与反斜杠。 */
    public static String safeRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.length() > 512
                || relativePath.indexOf('\\') >= 0 || relativePath.startsWith("/") || relativePath.endsWith("/")) {
            throw new IllegalArgumentException("资源路径非法");
        }
        for (String part : relativePath.split("/", -1)) {
            if (!SAFE_NAME.matcher(part).matches() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("资源路径非法");
            }
        }
        return relativePath;
    }
}
