package com.toonflow.server.asset;

import java.nio.charset.StandardCharsets;

/** 仅用于验证媒体类型识别和对象生命周期的最小文件头。 */
final class MediaHeaders {
    private MediaHeaders() {}

    static byte[] wavBytes() {
        byte[] bytes = new byte[44];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, bytes, 0, 4);
        bytes[4] = 36;
        System.arraycopy("WAVE".getBytes(StandardCharsets.US_ASCII), 0, bytes, 8, 4);
        System.arraycopy("fmt ".getBytes(StandardCharsets.US_ASCII), 0, bytes, 12, 4);
        bytes[16] = 16;
        bytes[20] = 1;
        bytes[22] = 1;
        bytes[24] = 0x44;
        bytes[25] = (byte) 0xAC;
        bytes[28] = (byte) 0x88;
        bytes[29] = 0x58;
        bytes[34] = 16;
        System.arraycopy("data".getBytes(StandardCharsets.US_ASCII), 0, bytes, 36, 4);
        return bytes;
    }

    static byte[] mp4Bytes() {
        byte[] bytes = new byte[32];
        bytes[3] = 0x20;
        System.arraycopy("ftypisom".getBytes(StandardCharsets.US_ASCII), 0, bytes, 4, 8);
        return bytes;
    }
}
