import { createHash } from 'node:crypto';
import { config } from '../lib/env.mjs';
import { mediaSample, gifContentNamedPng, oversizedImage, pngBuffer } from '../lib/fixtures.mjs';

/**
 * UP-*：资产上传（图片/视频/音频）、SHA-256 去重、体积上限 413、魔数校验 415、
 * HTTP Range 206 断点续传与 416/304 边界。
 */
export default {
  id: 'upload',
  title: '资产上传与媒体传输',

  async setup(ctx) {
    ctx.state.personal = '/api/assets';
  },

  define(test) {
    test('UP-01', '上传图片成功：mediaType/byteSize/名称派生/去路径化 contentUrl', 'P0', async (ctx, assert) => {
      const sample = mediaSample('image');
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal' },
        file: { ...sample, filename: `qa_up_img_${ctx.runId}.png` },
      });
      const asset = assert.data(res, '上传图片');
      ctx.state.imageAssetId = asset.id;
      ctx.state.imageBytes = sample.buffer;
      assert.eq(asset.mediaType, 'image', 'mediaType');
      assert.eq(asset.byteSize, sample.buffer.length, 'byteSize 应等于真实字节数');
      assert.eq(asset.name, `qa_up_img_${ctx.runId}`, '名称应取文件名去扩展名');
      assert.eq(asset.extension, 'png', 'extension');
      assert.eq(asset.sourceType, 'upload', 'sourceType');
      assert.match(String(asset.contentUrl), new RegExp(`/api/assets/${asset.id}/content`), 'contentUrl 形态');
      assert.eq(asset.deletedAt, null, '新上传资产不应处于回收站');
    });

    test('UP-02', '上传视频与音频成功并标记正确 mediaType', 'P0', async (ctx, assert) => {
      for (const kind of ['video', 'audio', 'wav']) {
        const sample = mediaSample(kind);
        const res = await ctx.clients.owner.upload('/api/assets/upload', {
          fields: { scope: 'personal' },
          file: { ...sample, filename: `qa_up_${kind}_${ctx.runId}.${sample.filename.split('.').pop()}` },
        });
        const asset = assert.data(res, `上传 ${kind}`);
        const expected = kind === 'video' ? 'video' : 'audio';
        assert.eq(asset.mediaType, expected, `${kind} mediaType`);
        assert.eq(asset.byteSize, sample.buffer.length, `${kind} byteSize`);
      }
    });

    test('UP-03', '重复文件按 SHA-256 去重且删除其一不影响另一份内容', 'P0', async (ctx, assert) => {
      const sample = mediaSample('image');
      const first = assert.data(
        await ctx.clients.owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_dup_a_${ctx.runId}` },
          file: { ...sample },
        }),
        '第一次上传',
      );
      const second = assert.data(
        await ctx.clients.owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_dup_b_${ctx.runId}` },
          file: { ...sample },
        }),
        '第二次上传',
      );
      assert.ne(first.id, second.id, '两次上传应产生两条资产记录');
      assert.eq(first.byteSize, second.byteSize, '去重后字节数一致');

      // M2：直接比对 VO 上的 contentSha256，避免下载全量字节来验证"同一物理对象"。
      const expectedSha = createHash('sha256').update(sample.buffer).digest('hex');
      assert.match(first.contentSha256, /^[0-9a-f]{64}$/, 'contentSha256 应为 64 位小写 hex');
      assert.eq(first.contentSha256, expectedSha, 'contentSha256 应与上传内容一致');
      assert.eq(second.contentSha256, expectedSha, '去重后两条资产应指向同一物理对象');

      const del = await ctx.clients.owner.delete(`/api/assets/${second.id}`);
      assert.status(del, 200, '软删除重复资产');
      const purge = await ctx.clients.owner.delete('/api/assets/trash', {
        json: { scope: 'personal', assetIds: [second.id] },
      });
      assert.status(purge, 200, '彻底删除重复资产');

      const survive = await ctx.clients.owner.raw(`/api/assets/${first.id}/content`);
      assert.status(survive, 200, '去重对象仍应可读');
      assert.ok(
        Buffer.compare(survive.buffer, sample.buffer) === 0,
        `彻底删除一份引用后另一份内容被破坏：${survive.buffer.length} vs ${sample.buffer.length}`,
      );
    });

    test('UP-04', '图片超过体积上限返回 413 PAYLOAD_TOO_LARGE', 'P0', async (ctx, assert) => {
      // 上限取自 `toonflow.assets.max-image-bytes`（默认 50MB）；测试环境调小后此用例秒级完成。
      const big = oversizedImage(config.maxImageBytes);
      const limitMb = Math.round((config.maxImageBytes / 1024 / 1024) * 10) / 10;
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal', name: `qa_big_${ctx.runId}` },
        file: { buffer: big, filename: `qa_big_${ctx.runId}.png`, type: 'image/png' },
        label: `上传超限图片（上限 ${limitMb}MB）`,
      });
      assert.status(res, 413, `超过图片体积上限（${limitMb}MB）`);
      assert.code(res, 'PAYLOAD_TOO_LARGE', '超过图片体积上限');
    });

    test('UP-05', '伪装扩展名（内容为 GIF 声明 .png）返回 415', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal', name: `qa_fake_${ctx.runId}` },
        file: { buffer: gifContentNamedPng(), filename: `qa_fake_${ctx.runId}.png`, type: 'image/png' },
      });
      assert.status(res, 415, '魔数不匹配');
      assert.code(res, 'UNSUPPORTED_MEDIA_TYPE', '魔数不匹配');
    });

    test('UP-06', '扩展名白名单：.exe 与无扩展名文件返回 415', 'P1', async (ctx, assert) => {
      const exe = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal' },
        file: { buffer: Buffer.from('MZ fake'), filename: `qa_${ctx.runId}.exe`, type: 'application/octet-stream' },
      });
      assert.status(exe, 415, 'exe 扩展名');
      const noExt = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal' },
        file: { buffer: Buffer.from('plain'), filename: `qa_${ctx.runId}`, type: 'application/octet-stream' },
      });
      assert.status(noExt, 415, '无扩展名');
    });

    test('UP-07', 'HTTP Range 断点续传返回 206 与正确分片', 'P0', async (ctx, assert) => {
      const assetId = ctx.state.imageAssetId;
      const size = ctx.state.imageBytes.length;
      const res = await ctx.clients.owner.raw(`/api/assets/${assetId}/content`, { range: 'bytes=0-9' });
      assert.status(res, 206, 'Range 前 10 字节');
      assert.eq(res.buffer.length, 10, '206 分片长度');
      assert.eq(res.headers['content-range'], `bytes 0-9/${size}`, 'Content-Range 头');
      assert.ok(
        Buffer.compare(res.buffer, ctx.state.imageBytes.subarray(0, 10)) === 0,
        '206 分片内容应与原文件一致',
      );

      const tailStart = size - 4;
      const tail = await ctx.clients.owner.raw(`/api/assets/${assetId}/content`, { range: `bytes=${tailStart}-` });
      assert.status(tail, 206, 'Range 尾部');
      assert.eq(tail.buffer.length, 4, '尾部续传长度');
    });

    test('UP-08', '越界 Range 返回 416 且带 bytes */size', 'P1', async (ctx, assert) => {
      const size = ctx.state.imageBytes.length;
      const res = await ctx.clients.owner.raw(`/api/assets/${ctx.state.imageAssetId}/content`, {
        range: `bytes=${size + 1000}-${size + 2000}`,
      });
      assert.status(res, 416, '越界 Range');
      assert.eq(res.headers['content-range'], `bytes */${size}`, '416 Content-Range');
    });

    test('UP-09', 'ETag 条件请求返回 304 且无响应体', 'P1', async (ctx, assert) => {
      const first = await ctx.clients.owner.raw(`/api/assets/${ctx.state.imageAssetId}/content`);
      assert.status(first, 200, '首次取内容');
      const etag = first.headers.etag;
      assert.ok(etag && etag.startsWith('"'), `应下发强 ETag，实际 ${etag}`);
      const cached = await ctx.clients.owner.raw(`/api/assets/${ctx.state.imageAssetId}/content`, {
        ifNoneMatch: etag,
      });
      assert.status(cached, 304, 'ETag 命中');
      assert.eq(cached.buffer.length, 0, '304 不应返回响应体');
    });

    test('UP-10', '上传可指定 folderId/tagIds 并回显', 'P1', async (ctx, assert) => {
      const folder = assert.data(
        await ctx.clients.owner.post('/api/assets/folders', {
          json: { scope: 'personal', name: `qa_up_folder_${ctx.runId}` },
        }),
        '创建文件夹',
      );
      const tags = assert.data(await ctx.clients.owner.get('/api/assets/tags', { query: { scope: 'personal' } }), '列标签');
      const preset = tags.find((tag) => tag.presetKey === 'character');
      assert.ok(preset, '缺少预设标签 character');
      const custom = assert.data(
        await ctx.clients.owner.post('/api/assets/tags', {
          json: { scope: 'personal', name: `qa_up_tag_${ctx.runId}` },
        }),
        '创建自定义标签',
      );

      const asset = assert.data(
        await ctx.clients.owner.upload('/api/assets/upload', {
          fields: {
            scope: 'personal',
            folderId: folder.id,
            tagIds: `${preset.id},${custom.id}`,
            name: `qa_up_tagged_${ctx.runId}`,
          },
          file: { ...mediaSample('image') },
        }),
        '上传带文件夹与标签的资产',
      );
      assert.eq(asset.folderId, folder.id, 'folderId 回显');
      const tagIds = (asset.tags ?? []).map((tag) => tag.id).sort();
      assert.eq(tagIds.join(','), [preset.id, custom.id].sort().join(','), '标签回显');
    });

    test('UP-11', '上传到不存在的文件夹返回 404 ENOENT', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal', folderId: '00000000-0000-0000-0000-0000000000ff' },
        file: { ...mediaSample('image') },
      });
      assert.status(res, 404, '不存在的文件夹');
      assert.code(res, 'ENOENT', '不存在的文件夹');
    });

    test('UP-12', '空文件返回 400', 'P2', async (ctx, assert) => {
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal', name: `qa_empty_${ctx.runId}` },
        file: { buffer: pngBuffer().subarray(0, 0), filename: `qa_empty_${ctx.runId}.png`, type: 'image/png' },
      });
      assert.status(res, 400, '空文件');
    });

    test('UP-13', '视频截帧上传：sourceType=video_frame + sourceVideoAssetId 落 generationMeta', 'P0', async (ctx, assert) => {
      const video = assert.data(
        await ctx.clients.owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_frame_src_${ctx.runId}` },
          file: { ...mediaSample('video'), filename: `qa_frame_src_${ctx.runId}.mp4` },
        }),
        '上传源视频',
      );
      const frame = assert.data(
        await ctx.clients.owner.upload('/api/assets/upload', {
          fields: {
            scope: 'personal',
            name: `qa_frame_${ctx.runId}`,
            sourceType: 'video_frame',
            sourceVideoAssetId: video.id,
          },
          file: { ...mediaSample('image'), filename: `qa_frame_${ctx.runId}.png` },
        }),
        '截帧上传',
      );
      assert.eq(frame.sourceType, 'video_frame', 'sourceType 应保留 video_frame');
      assert.eq(frame.mediaType, 'image', '截帧产物应为图片');
      assert.eq(frame.generationMeta?.sourceVideoAssetId, video.id, 'generationMeta.sourceVideoAssetId 应回写源视频');
      const detail = assert.data(await ctx.clients.owner.get(`/api/assets/${frame.id}`), '截帧详情');
      assert.eq(detail.sourceType, 'video_frame', '详情应保持截帧语义');
    });

    test('UP-14', 'sourceType 非法取值返回 400', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'personal', name: `qa_bad_st_${ctx.runId}`, sourceType: 'ffmpeg_export' },
        file: { ...mediaSample('image') },
      });
      assert.status(res, 400, '非法 sourceType');
      assert.match(String(res.text), /sourceType/i, '错误信息应指明 sourceType');
    });
  },
};
