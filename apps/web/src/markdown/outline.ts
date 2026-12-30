import type { TextRange } from "@/lib/canvasText";

export type MarkdownHeading = {
  id: string;
  level: 1 | 2 | 3;
  text: string;
  start: number;
  end: number;
  sectionEnd: number;
};

export type TextSearchMatch = {
  start: number;
  end: number;
};

type PmLikeDoc = {
  childCount: number;
  child(index: number): { textContent: string; nodeSize: number };
};

export function parseHeadings(text: string): MarkdownHeading[] {
  const headings: MarkdownHeading[] = [];
  let offset = 0;
  let fenceChar = "";
  let fenceLen = 0;
  const len = text.length;

  while (offset < len) {
    let lineEnd = text.indexOf("\n", offset);
    let nextOffset: number;
    if (lineEnd === -1) {
      lineEnd = len;
      nextOffset = len;
    } else {
      nextOffset = lineEnd + 1;
      if (lineEnd > offset && text.charCodeAt(lineEnd - 1) === 13) lineEnd--;
    }

    const line = text.slice(offset, lineEnd);
    const trimmed = line.trimStart();

    if (fenceChar) {
      const closeMatch = trimmed.match(/^(`{3,}|~{3,})\s*$/);
      if (closeMatch && closeMatch[1][0] === fenceChar && closeMatch[1].length >= fenceLen) {
        fenceChar = "";
        fenceLen = 0;
      }
    } else {
      const openMatch = trimmed.match(/^(`{3,}|~{3,})/);
      if (openMatch) {
        fenceChar = openMatch[1][0];
        fenceLen = openMatch[1].length;
      } else {
        const headingMatch = line.match(/^(#{1,3})[ \t]+(.+?)\s*#*$/);
        if (headingMatch) {
          const level = headingMatch[1].length as 1 | 2 | 3;
          const title = headingMatch[2].trim();
          if (title) {
            headings.push({
              id: `${offset}:${level}`,
              level,
              text: title,
              start: offset,
              end: lineEnd,
              sectionEnd: len,
            });
          }
        }
      }
    }

    offset = nextOffset;
  }

  for (let i = 0; i < headings.length; i++) {
    for (let j = i + 1; j < headings.length; j++) {
      if (headings[j].level <= headings[i].level) {
        headings[i].sectionEnd = headings[j].start;
        break;
      }
    }
  }

  return headings;
}

export function chapterAtOffset(headings: MarkdownHeading[], offset: number): MarkdownHeading | undefined {
  let active: MarkdownHeading | undefined;
  for (const heading of headings) {
    if (heading.start <= offset) active = heading;
    else break;
  }
  return active;
}

export function findAllMatches(text: string, query: string, maxMatches = 2000): {
  matches: TextSearchMatch[];
  total: number;
  truncated: boolean;
} {
  const needle = query.trim().toLowerCase();
  if (!needle) return { matches: [], total: 0, truncated: false };
  const haystack = text.toLowerCase();
  const matches: TextSearchMatch[] = [];
  let total = 0;
  let pos = 0;
  const step = needle.length;
  while (pos <= haystack.length - step) {
    const idx = haystack.indexOf(needle, pos);
    if (idx === -1) break;
    total++;
    if (matches.length < maxMatches) {
      matches.push({ start: idx, end: idx + step });
    }
    pos = idx + step;
  }
  return { matches, total, truncated: total > matches.length };
}

export function adjustRangeToSurrogates(text: string, start: number, end: number): TextRange | undefined {
  let from = Math.max(0, Math.min(start, text.length));
  let to = Math.max(0, Math.min(end, text.length));
  if (from > to) [from, to] = [to, from];
  if (from === to) return undefined;
  const startCode = text.charCodeAt(from);
  if (startCode >= 0xdc00 && startCode <= 0xdfff && from > 0) from--;
  const endCode = text.charCodeAt(to - 1);
  if (endCode >= 0xd800 && endCode <= 0xdbff && to < text.length) to++;
  return to > from ? { start: from, end: to } : undefined;
}

export function stripMarkdownPreview(text: string, maxLength = 320): string {
  const lines = text
    .slice(0, maxLength * 2)
    .split(/\r\n?|\n/)
    .map(line => line.replace(/^#{1,6}\s+/, "").trim())
    .filter(Boolean);
  const joined = lines.join("\n");
  return joined.length > maxLength ? joined.slice(0, maxLength) + "…" : joined;
}

export function offsetToPmPos(doc: PmLikeDoc, offset: number, text: string): number {
  let pmCursor = 0;
  let strCursor = 0;
  for (let i = 0; i < doc.childCount; i++) {
    const child = doc.child(i);
    const len = child.textContent.length;
    if (offset <= strCursor + len) {
      return pmCursor + 1 + Math.max(0, offset - strCursor);
    }
    const nl = text.startsWith("\r\n",strCursor + len) ? 2 : 1;
    if (i < doc.childCount - 1 && offset < strCursor + len + nl) {
      return pmCursor + 1 + len;
    }
    pmCursor += child.nodeSize;
    strCursor += len + nl;
  }
  return Math.max(1, pmCursor - 1);
}

export function pmPosToOffset(doc: PmLikeDoc, pmPos: number, text: string): number {
  let pmCursor = 0;
  let strCursor = 0;
  for (let i = 0; i < doc.childCount; i++) {
    const child = doc.child(i);
    const len = child.textContent.length;
    if (pmPos <= pmCursor + 1) return strCursor;
    if (pmPos <= pmCursor + 1 + len) return strCursor + (pmPos - (pmCursor + 1));
    pmCursor += child.nodeSize;
    strCursor += len + (text.startsWith("\r\n",strCursor + len) ? 2 : 1);
  }
  return text.length;
}
