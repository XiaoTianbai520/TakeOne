// 助手附件支持直接解码的文本格式。
export const textFormats: Record<string, string> = {
  txt: "text/plain", text: "text/plain", log: "text/x-log",
  html: "text/html", htm: "text/html", xhtml: "application/xhtml+xml",
  md: "text/markdown", markdown: "text/markdown", mdx: "text/mdx", rst: "text/x-rst", adoc: "text/asciidoc",
  json: "application/json", jsonc: "application/jsonc", json5: "application/json5", jsonl: "application/x-ndjson", ndjson: "application/x-ndjson",
  xml: "application/xml", xsl: "application/xslt+xml", xslt: "application/xslt+xml", xsd: "application/xml",
  yaml: "application/yaml", yml: "application/yaml", toml: "application/toml", ini: "text/x-ini", cfg: "text/x-ini", conf: "text/x-config", env: "text/x-env", properties: "text/x-properties",
  js: "text/javascript", mjs: "text/javascript", cjs: "text/javascript", jsx: "text/jsx",
  ts: "text/typescript", mts: "text/typescript", cts: "text/typescript", tsx: "text/tsx",
  vue: "text/x-vue", svelte: "text/x-svelte", astro: "text/x-astro", css: "text/css", scss: "text/x-scss", sass: "text/x-sass", less: "text/x-less",
  py: "text/x-python", pyw: "text/x-python", java: "text/x-java", kt: "text/x-kotlin", kts: "text/x-kotlin", cs: "text/x-csharp",
  c: "text/x-c", h: "text/x-c", cpp: "text/x-c++", cxx: "text/x-c++", cc: "text/x-c++", hpp: "text/x-c++",
  go: "text/x-go", rs: "text/x-rust", rb: "text/x-ruby", php: "text/x-php", swift: "text/x-swift", m: "text/x-objectivec", mm: "text/x-objectivec",
  sh: "text/x-shellscript", bash: "text/x-shellscript", zsh: "text/x-shellscript", ps1: "text/x-powershell", psm1: "text/x-powershell", bat: "text/x-bat", cmd: "text/x-bat",
  sql: "application/sql", graphql: "application/graphql", gql: "application/graphql", proto: "text/x-protobuf", lua: "text/x-lua", r: "text/x-r", dart: "text/x-dart", ipynb: "application/json",
  tex: "text/x-tex", bib: "text/x-bibtex", srt: "application/x-subrip", vtt: "text/vtt", tsv: "text/tab-separated-values", diff: "text/x-diff", patch: "text/x-diff",
};

const textMimeAliases: Record<string, string> = {
  "application/javascript": "text/javascript", "application/x-javascript": "text/javascript",
  "application/typescript": "text/typescript", "application/x-typescript": "text/typescript",
  "application/python": "text/x-python", "application/x-python": "text/x-python",
  "application/sh": "text/x-shellscript", "application/x-sh": "text/x-shellscript", "application/shellscript": "text/x-shellscript", "application/x-shellscript": "text/x-shellscript",
  "application/php": "text/x-php", "application/x-php": "text/x-php", "application/x-httpd-php": "text/x-php",
  "text/xml": "application/xml", "text/yaml": "application/yaml", "text/x-yaml": "application/yaml", "application/x-yaml": "application/yaml",
};

export function getTextMimeType(name: string, mimeType = ""): string | undefined {
  const filename = name.split(/[\\/]/).pop()?.toLowerCase() ?? "";
  if (/^(?:readme|license|licence|notice|changelog|authors|copying)$/.test(filename)) return "text/plain";
  if (/^(?:dockerfile|makefile|gemfile|\.gitignore|\.gitattributes|\.editorconfig|\.npmrc|\.env(?:\..+)?)$/.test(filename)) return "text/x-config";
  const extension = filename.match(/\.([^.]+)$/)?.[1] ?? "";
  if (Object.hasOwn(textFormats, extension)) return textFormats[extension];
  const raw = mimeType.split(";")[0].trim().toLowerCase();
  const normalized = Object.hasOwn(textMimeAliases, raw) ? textMimeAliases[raw] : raw;
  if (/^text\/[\w.+-]+$/.test(normalized) || /^application\/(?:[\w.-]+\+(?:json|xml)|(?:x-)?(?:json|jsonc|json5|ndjson|xml|yaml|toml|javascript|typescript|sql|graphql|sh|shellscript|python|php|subrip))$/.test(normalized)) return normalized;
}

export const textFileAccept = `${Object.keys(textFormats).map(extension => `.${extension}`).join(",")},text/*,application/json,application/xml,application/yaml`;

export function decodeTextFile(bytes: Uint8Array): string {
  const encoding = bytes[0] === 0xff && bytes[1] === 0xfe ? "utf-16le"
    : bytes[0] === 0xfe && bytes[1] === 0xff ? "utf-16be" : "utf-8";
  try {
    const text = new TextDecoder(encoding, { fatal: true }).decode(bytes);
    if (text.includes("\0")) throw new Error("binary");
    return text;
  } catch {
    throw new Error("文件不是受支持的 UTF-8 或带 BOM 的 UTF-16 文本，请先转换编码后重试");
  }
}
