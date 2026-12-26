package com.toonflow.server.service.workspacefile;

/** 文本快照：正文 + 编码 + 乐观锁 revision（十进制字符串）。写回时把 revision 原样作为 expectedRevision。 */
public record TextSnapshotView(String text, String encoding, String revision, String sha256, String fileId) {
}
