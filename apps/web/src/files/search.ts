import axios from "axios";
import type { ProjectFiles } from "../canvas/files";
import type { Snapshot } from "../markdown/draft";
import { errorText } from "../session";
import { list } from "./entries";

export type Match = { start: number; end: number; line: number; column: number; before: string; text: string; after: string };
export type Result = {
  path: string;
  snapshot: Snapshot;
  matches: Match[];
  incomplete: boolean;
  selected: boolean;
  saved?: boolean;
  error?: string;
};

function find(text: string, needle: string, sensitive: boolean, limit: number) {
  const expression = new RegExp(needle.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"), sensitive ? "gu" : "giu");
  const matches: Match[] = [];
  let line = 1;
  let startOfLine = 0;
  const breaks = /\r\n?|\n/g;
  let next = breaks.exec(text);
  for (const match of text.matchAll(expression)) {
    if (matches.length === limit) return { matches, incomplete: true };
    const start = match.index;
    const end = start + match[0].length;
    while (next && next.index < start) {
      line++;
      startOfLine = next.index + next[0].length;
      next = breaks.exec(text);
    }
    matches.push({
      start,
      end,
      line,
      column: start - startOfLine + 1,
      text: match[0],
      before: text.slice(Math.max(startOfLine, start - 60), start),
      after: text.slice(end, Math.min(next?.index ?? text.length, end + 100)),
    });
  }
  return { matches, incomplete: false };
}

export function replaceMatches({ snapshot, matches }: Result, replacement: string) {
  let value = "";
  let last = 0;
  for (const match of matches) {
    value += snapshot.text.slice(last, match.start) + replacement;
    last = match.end;
  }
  return value + snapshot.text.slice(last);
}

export async function search(files: ProjectFiles, signal: AbortSignal, query: string, sensitive: boolean) {
  const rows: Result[] = [];
  const errors: string[] = [];
  let remaining = 500;
  let bytes = 0;
  let checked = 0;
  let skipped = 0;
  let limited = false;
  for (const entry of await list(files, signal)) {
    signal.throwIfAborted();
    if (entry.type !== "file" || entry.kind === "canvas" || /^(image|video|audio)$/.test(entry.kind)) continue;
    if (++checked > 1000 || remaining === 0) {
      limited = true;
      break;
    }
    if (entry.sizeBytes > 2 * 1024 * 1024) {
      skipped++;
      continue;
    }
    if ((bytes += entry.sizeBytes) > 20 * 1024 * 1024) {
      limited = true;
      break;
    }
    try {
      const snapshot = await files.readTextSnapshot(entry.path, {
        signal,
        maxBytes: 2 * 1024 * 1024,
        expectedFileId: entry.id,
        expectedRevision: entry.revision,
      });
      if (/\.json$/i.test(entry.path) && /"toonflowCanvas"\s*:\s*true\b/.test(snapshot.text)) continue;
      const found = find(snapshot.text, query, sensitive, remaining);
      if (!found.matches.length) continue;
      remaining -= found.matches.length;
      if (found.incomplete) limited = true;
      rows.push({ path: entry.path, snapshot, ...found, selected: !found.incomplete });
    } catch (reason) {
      signal.throwIfAborted();
      if (axios.isAxiosError(reason) && [413, 415].includes(reason.response?.status ?? 0)) skipped++;
      else errors.push(entry.path + " · " + errorText(reason));
    }
  }
  return { rows, errors, limited, skipped };
}
