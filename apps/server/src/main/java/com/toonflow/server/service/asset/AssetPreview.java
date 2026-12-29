package com.toonflow.server.service.asset;

import com.toonflow.server.storage.ObjectStorage;
import java.io.InputStream;

/** 原件与作品参考共享单段 Range 读取规则，调用方先核对当前授权。 */
public record AssetPreview(String mimeType, long size, InputStream stream, long start, long length) {
    static AssetPreview open(ObjectStorage storage, String key, long size, String mime, String header) {
        long start = 0, length = size;
        if (header != null) {
            try {
                var ranges = org.springframework.http.HttpRange.parseRanges(header);
                if (ranges.size() != 1) throw new IllegalArgumentException();
                var range = ranges.getFirst();
                start = range.getRangeStart(size);
                length = range.getRangeEnd(size) - start + 1;
                if (start < 0 || length <= 0) throw new IllegalArgumentException();
            } catch (IllegalArgumentException invalid) {
                return new AssetPreview(mime, size, null, 0, 0);
            }
        }
        return new AssetPreview(mime, size, header == null ? storage.open(key) : storage.openRange(key, start, length),
                start, length);
    }
}
