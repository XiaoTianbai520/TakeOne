package com.toonflow.server.service.asset;

/**
 * #36 素材可读（导入完成 / 生成收录成功 / 复制入库成功）后的确定性整理触发事件。
 * 监听方只执行本地规则，不做任何模型调用；异常被监听方吞掉，绝不阻塞素材立即可用。
 */
public record AssetReadyEvent(long userId, String assetId) {
}
