import { inflateRawSync } from 'node:zlib';
import { createHash } from 'node:crypto';

/**
 * 最小 ZIP 读取器（零依赖）：只为验证 `POST /api/assets/batchDownload` 的产物。
 * 支持 store(0) 与 deflate(8) 两种存储方式——服务端流式打包通常是这两种之一。
 * 不做 ZIP64 / 加密 / 分卷；遇到即明确报错，避免"验过其实没验"。
 */

const EOCD_SIGNATURE = 0x06054b50;
const CENTRAL_SIGNATURE = 0x02014b50;
const LOCAL_SIGNATURE = 0x04034b50;

const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let i = 0; i < 256; i += 1) {
    let value = i;
    for (let bit = 0; bit < 8; bit += 1) {
      value = value & 1 ? 0xedb88320 ^ (value >>> 1) : value >>> 1;
    }
    table[i] = value;
  }
  return table;
})();

export function crc32(buffer) {
  let crc = -1;
  for (const byte of buffer) crc = CRC_TABLE[(crc ^ byte) & 0xff] ^ (crc >>> 8);
  return (crc ^ -1) >>> 0;
}

export function isZip(buffer) {
  return Buffer.isBuffer(buffer) && buffer.length >= 4 && buffer.readUInt32LE(0) === LOCAL_SIGNATURE;
}

function findEndOfCentralDirectory(buffer) {
  const min = Math.max(0, buffer.length - 0xffff - 22);
  for (let offset = buffer.length - 22; offset >= min; offset -= 1) {
    if (buffer.readUInt32LE(offset) === EOCD_SIGNATURE) return offset;
  }
  throw new Error('不是合法 ZIP：找不到中央目录结束标记');
}

/**
 * 解出全部条目。
 * @returns {Array<{name:string,size:number,crc32:number,sha256:string,method:number,data:Buffer}>}
 */
export function readZip(buffer) {
  if (!isZip(buffer)) throw new Error('不是合法 ZIP：缺少 PK\\x03\\x04 头');
  const eocd = findEndOfCentralDirectory(buffer);
  const total = buffer.readUInt16LE(eocd + 10);
  const centralOffset = buffer.readUInt32LE(eocd + 16);
  if (total === 0xffff || centralOffset === 0xffffffff) throw new Error('不支持 ZIP64');

  const entries = [];
  let cursor = centralOffset;
  for (let index = 0; index < total; index += 1) {
    if (buffer.readUInt32LE(cursor) !== CENTRAL_SIGNATURE) {
      throw new Error(`中央目录第 ${index} 项签名错误（偏移 ${cursor}）`);
    }
    const flags = buffer.readUInt16LE(cursor + 8);
    const method = buffer.readUInt16LE(cursor + 10);
    const expectedCrc = buffer.readUInt32LE(cursor + 16);
    const compressedSize = buffer.readUInt32LE(cursor + 20);
    const uncompressedSize = buffer.readUInt32LE(cursor + 24);
    const nameLength = buffer.readUInt16LE(cursor + 28);
    const extraLength = buffer.readUInt16LE(cursor + 30);
    const commentLength = buffer.readUInt16LE(cursor + 32);
    const localOffset = buffer.readUInt32LE(cursor + 42);
    const name = buffer.toString(flags & 0x800 ? 'utf8' : 'latin1', cursor + 46, cursor + 46 + nameLength);

    if (flags & 0x1) throw new Error(`不支持加密条目：${name}`);
    if (buffer.readUInt32LE(localOffset) !== LOCAL_SIGNATURE) throw new Error(`本地头签名错误：${name}`);
    const localNameLength = buffer.readUInt16LE(localOffset + 26);
    const localExtraLength = buffer.readUInt16LE(localOffset + 28);
    const dataStart = localOffset + 30 + localNameLength + localExtraLength;
    const raw = buffer.subarray(dataStart, dataStart + compressedSize);

    let data;
    if (method === 0) data = Buffer.from(raw);
    else if (method === 8) data = inflateRawSync(raw);
    else throw new Error(`不支持的压缩方式 ${method}：${name}`);

    if (data.length !== uncompressedSize) {
      throw new Error(`条目 ${name} 解压长度不符：声明 ${uncompressedSize}，实际 ${data.length}`);
    }
    const actualCrc = crc32(data);
    if (actualCrc !== expectedCrc) {
      throw new Error(`条目 ${name} CRC 校验失败：声明 ${expectedCrc.toString(16)}，实际 ${actualCrc.toString(16)}`);
    }
    entries.push({
      name,
      size: data.length,
      crc32: actualCrc,
      sha256: createHash('sha256').update(data).digest('hex'),
      method,
      data,
    });
    cursor += 46 + nameLength + extraLength + commentLength;
  }
  return entries;
}
