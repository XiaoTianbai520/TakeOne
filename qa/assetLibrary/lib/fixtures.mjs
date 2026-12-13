import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

/**
 * 测试媒体样本：图片/音频只需满足「扩展名白名单 + Magic Bytes」校验；
 * 视频需要真实可解码（FFmpeg 合成与首帧缩略图链路会真正解码），故读取旁置的 1 秒 testsrc 短片。
 */
const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
/** 1x1 PNG（含 IHDR/IDAT/IEND），用于详情与缩略图链路。 */
const PNG_1X1 = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==',
  'base64',
);

export function pngBuffer(paddingBytes = 0) {
  if (paddingBytes <= 0) return PNG_1X1;
  return Buffer.concat([PNG_SIGNATURE, Buffer.alloc(paddingBytes, 0x42), PNG_1X1.subarray(8)]);
}

/** ftyp 盒（isom/iso2/mp41）——mp4 / m4v / m4a / mov 的魔数校验共用。 */
export function mp4Buffer() {
  const box = Buffer.alloc(24);
  box.writeUInt32BE(24, 0);
  box.write('ftyp', 4, 'ascii');
  box.write('isom', 8, 'ascii');
  box.writeUInt32BE(0x200, 12);
  box.write('iso2', 16, 'ascii');
  box.write('mp41', 20, 'ascii');
  return box;
}

/** 真实可解码的 1 秒测试短片（96x96、10fps、H.264）；缺失时回退到 ftyp 盒。 */
export function qaClipBuffer() {
  try {
    return readFileSync(fileURLToPath(new URL('../fixtures/qaClip.mp4', import.meta.url)));
  } catch {
    return mp4Buffer();
  }
}

export function mp3Buffer() {
  return Buffer.concat([Buffer.from('ID3', 'ascii'), Buffer.from([0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]), Buffer.alloc(64, 0)]);
}

export function wavBuffer() {
  const header = Buffer.alloc(44);
  header.write('RIFF', 0, 'ascii');
  header.writeUInt32LE(36, 4);
  header.write('WAVE', 8, 'ascii');
  header.write('fmt ', 12, 'ascii');
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(1, 22);
  header.writeUInt32LE(8000, 24);
  header.writeUInt32LE(8000, 28);
  header.writeUInt16LE(1, 32);
  header.writeUInt16LE(8, 34);
  header.write('data', 36, 'ascii');
  header.writeUInt32LE(0, 40);
  return header;
}

/** 伪装扩展名：内容为 GIF 却声明 .png，应被魔数校验拒绝（415）。 */
export function gifContentNamedPng() {
  return Buffer.concat([Buffer.from('GIF89a', 'ascii'), Buffer.alloc(32, 0x00)]);
}

/**
 * 恰好越过上限 1 字节的 PNG。
 * 默认 50MB（`toonflow.assets.max-image-bytes`）；测试环境把上限调到 1MB 时可瞬间产出。
 */
export function oversizedImage(limitBytes = 50 * 1024 * 1024) {
  const padding = Math.max(1, limitBytes - PNG_1X1.length + 1);
  return pngBuffer(padding);
}

/** 兼容旧调用：默认 50MB 上限下的超大 PNG。 */
export function oversizedPng() {
  return oversizedImage();
}

/** 恰好越过视频/音频上限 1 字节的 mp4。 */
export function oversizedVideo(limitBytes = 500 * 1024 * 1024) {
  const head = mp4Buffer();
  return Buffer.concat([head, Buffer.alloc(Math.max(1, limitBytes - head.length + 1), 0x11)]);
}

export function mediaSample(kind) {
  if (kind === 'videoUnique' || kind === 'clipUnique') {
    // QA 数据目录被清理后，库里的 storage_object 行仍可能指向已不存在的文件；
    // 视频样本追加一个合法的 free 盒让内容每次唯一，避免 SHA-256 去重命中这些孤儿对象。
    const base = qaClipBuffer();
    const payload = Buffer.from(`qa-${Date.now()}-${Math.random().toString(36).slice(2)}`);
    const size = Buffer.alloc(4);
    size.writeUInt32BE(payload.length + 8);
    return {
      buffer: Buffer.concat([base, size, Buffer.from('free', 'ascii'), payload]),
      filename: kind === 'clipUnique' ? 'qaClip.mp4' : 'sample.mp4',
      type: 'video/mp4',
    };
  }
  switch (kind) {
    case 'image':
      return { buffer: pngBuffer(), filename: 'sample.png', type: 'image/png' };
    case 'video':
      return { buffer: qaClipBuffer(), filename: 'sample.mp4', type: 'video/mp4' };
    case 'audio':
      return { buffer: mp3Buffer(), filename: 'sample.mp3', type: 'audio/mpeg' };
    case 'wav':
      return { buffer: wavBuffer(), filename: 'sample.wav', type: 'audio/wav' };
    case 'mismatch':
      // 扩展名合法（.mp4）但内容为 GIF：用于错误分支的路径零泄露探针。
      return { buffer: gifContentNamedPng(), filename: 'mismatch.mp4', type: 'video/mp4' };
    case 'clip':
      return { buffer: qaClipBuffer(), filename: 'qaClip.mp4', type: 'video/mp4' };
    default:
      throw new Error(`未知媒体样本: ${kind}`);
  }
}
