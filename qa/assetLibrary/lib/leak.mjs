/**
 * 路径零泄露断言（Spec §4.2「去路径化」红线）。
 * 对每个响应体（JSON 值 / 键名 / 原始文本）与响应头做递归扫描。
 */
export const VALUE_PATTERNS = [
  { name: 'dataWorkspaces', re: /data[\\/]+workspaces/i },
  { name: 'dataObjects', re: /data[\\/]+objects/i },
  { name: 'dataUsers', re: /data[\\/]+users/i },
  { name: 'objectShardPath', re: /\bobjects[\\/]+[0-9a-f]{2}[\\/]+[0-9a-f]{2}[\\/]/i },
  { name: 'windowsDrive', re: /\b[A-Za-z]:[\\/][^\s"'<>]*/ },
  { name: 'uncPath', re: /\\\\[A-Za-z0-9._-]+\\[A-Za-z0-9$._-]+/ },
  { name: 'posixVar', re: /(^|[\s"'(=:])\/var\//i },
  { name: 'posixHome', re: /(^|[\s"'(=:])\/home\//i },
  { name: 'posixUsers', re: /(^|[\s"'(=:])\/Users\//i },
  { name: 'posixTmp', re: /(^|[\s"'(=:])\/tmp\//i },
  { name: 'winTmp', re: /[\\/]\.tmp[\\/]/i },
  { name: 'fileScheme', re: /\bfile:\/\//i },
  { name: 'dataDirEnv', re: /TOONFLOW_DATA_DIR/i },
  { name: 'hiddenSystemDir', re: /\.toonflow\b/i },
  { name: 'storageKeyWord', re: /\bstorage[_-]?key\b/i },
  { name: 'objectKeyWord', re: /\bobject[_-]?key\b/i },
  { name: 'realPathWord', re: /\b(realPath|absolutePath|relativePath|diskPath|localPath)\b/ },
];

/**
 * 磁盘/存储内部字段名：一律禁止出现在响应里。
 */
const HARD_KEYS = new Set([
  'filepath', 'file_path', 'absolutepath', 'relativepath', 'realpath',
  'storagekey', 'storage_key', 'objectkey', 'object_key', 'diskpath', 'localpath',
]);

/**
 * 语义模糊的键：`path` 在参数校验信封里是「JSON 字段路径」（如 data[0].path = ["assetIds"]），
 * 不是磁盘路径，所以只在取值本身是路径字符串时才判违规。
 */
const SOFT_KEYS = new Set(['path', 'directory', 'file']);
const PATHISH = /([\\/]|[A-Za-z]:)/;

/** 扫描任意字符串，返回命中列表。 */
export function scanString(text) {
  if (typeof text !== 'string' || text.length === 0) return [];
  const hits = [];
  for (const { name, re } of VALUE_PATTERNS) {
    const match = text.match(re);
    if (match) hits.push({ rule: name, sample: match[0].slice(0, 160) });
  }
  return hits;
}

function walk(node, pathLabel, hits, depth = 0) {
  if (depth > 24 || node == null) return;
  if (typeof node === 'string') {
    for (const hit of scanString(node)) hits.push({ where: pathLabel, ...hit });
    return;
  }
  if (typeof node === 'number' || typeof node === 'boolean') return;
  if (Array.isArray(node)) {
    node.forEach((item, index) => walk(item, `${pathLabel}[${index}]`, hits, depth + 1));
    return;
  }
  if (typeof node === 'object') {
    for (const [key, value] of Object.entries(node)) {
      const lower = key.toLowerCase();
      if (HARD_KEYS.has(lower)) {
        hits.push({ where: `${pathLabel}.${key}`, rule: 'forbiddenKey', sample: key });
      } else if (SOFT_KEYS.has(lower) && typeof value === 'string' && PATHISH.test(value)) {
        hits.push({ where: `${pathLabel}.${key}`, rule: 'pathLikeValue', sample: `${key}=${value.slice(0, 120)}` });
      }
      walk(value, `${pathLabel}.${key}`, hits, depth + 1);
    }
  }
}

/**
 * 扫描一次响应：JSON 体、原始文本、响应头值。
 * 返回 { hits, sample } 供断言与报告使用。
 */
export function scanResponse({ label, status, headers, body, text }) {
  const hits = [];
  walk(body, '$body', hits);
  if (text) {
    for (const hit of scanString(text)) hits.push({ where: '$raw', ...hit });
  }
  if (headers) {
    for (const [name, value] of Object.entries(headers)) {
      if (value == null) continue;
      for (const hit of scanString(String(value))) hits.push({ where: `$header.${name}`, ...hit });
    }
  }
  return hits.map((hit) => ({ ...hit, label, status }));
}
