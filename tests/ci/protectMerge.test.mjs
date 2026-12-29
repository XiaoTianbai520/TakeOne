import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { jsonCli } from "./jsonCli.mjs";

const script = fileURLToPath(new URL("../../scripts/protectMerge.mjs", import.meta.url));
const read = (...parts) => readFileSync(join(...parts), "utf8");
const hash = text => createHash("sha256").update(text).digest("hex");
const draft = "docs/草 稿.md";

function fixture(t, incoming = "new\n2\n3\n4\n5\n") {
  const temp = realpathSync(tmpdir());
  const root = mkdtempSync(join(temp, "takeone merge "));
  t.after(() => {
    assert.equal(dirname(realpathSync(root)), temp);
    rmSync(root, { recursive: true, force: true });
  });
  const repo = join(root, "repo");
  const remote = join(root, "remote.git");
  const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !/^GIT_/i.test(name)));
  Object.assign(env, { HOME: root, USERPROFILE: root, TMPDIR: root, TMP: root, TEMP: root,
    GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: join(root, "empty") });
  const options = { cwd: repo, env, encoding: "utf8", windowsHide: true };
  const git = (...args) => execFileSync("git", args, options).trimEnd();
  function write(path, text) {
    mkdirSync(dirname(join(repo, path)), { recursive: true });
    writeFileSync(join(repo, path), text);
  }
  const { ok, fails } = jsonCli(script, options);
  mkdirSync(repo);
  git("init", "-q", "-b", "main");
  git("config", "user.name", "TakeOne tests");
  git("config", "user.email", "test@example.com");
  git("config", "core.autocrlf", "false");
  git("init", "--bare", "-q", "-b", "main", remote);
  git("remote", "add", "origin", remote);
  write(".gitignore", "private/\n");
  write("old.md", "renamed\n");
  write(draft, "1\n2\n3\n4\n5\n");
  for (let i = 1; i <= 3; i++) write(`docs/${i}.md`, "base\n");
  git("add", ".");
  git("commit", "-qm", "base");
  git("push", "-qu", "origin", "main");
  git("switch", "-qc", "feature");
  git("mv", "old.md", "renamed.md");
  write(draft, incoming);
  write("new.md", "incoming\n");
  git("add", ".");
  git("commit", "-qm", "feature");
  git("switch", "-q", "main");
  write(draft, "1\n2\n3\n4\nlocal\n");
  write("docs/1.md", "staged\n");
  git("add", "docs/1.md");
  for (let i = 1; i <= 9; i++) write(`docs/${i}.md`, `draft ${i}\n`);
  return { repo, root, ok, git, write, fails };
}

test("plan backs up four edits and six untracked files and previews the three-way result outside Git", t => {
  const { root, ok, git, repo } = fixture(t);
  const before = git("status", "--porcelain");
  const { directory, sha256, files, conflicts } = ok("plan", "feature");
  assert.equal(dirname(directory), root);
  assert.equal(files.length, 10);
  assert.deepEqual(conflicts, []);
  assert.equal(hash(read(directory, "manifest.json")), sha256);
  assert.equal(read(directory, "staged", "docs/1.md"), "staged\n");
  for (const file of files) {
    assert.equal(read(directory, "original", file.path), read(repo, file.path));
    assert.equal(file.sha256, hash(read(repo, file.path)));
  }
  assert.equal(read(directory, "result", draft), "new\n2\n3\n4\nlocal\n");
  assert.equal(git("status", "--porcelain"), before);
});

test("preflight rejects binary overlap, incoming links and staged conflicts without touching the draft", t => {
  const { repo, git, write, fails } = fixture(t);
  write(draft, "local\0binary");
  fails(/binary/i, "plan", "feature");
  write(draft, "other\n2\n3\n4\n5\n");
  git("add", draft);
  fails(/staged conflict/i, "plan", "feature");
  git("restore", "--staged", draft);
  const blob = git("rev-parse", "HEAD:old.md");
  git("update-index", "--add", "--cacheinfo", "120000," + blob + ",incoming-link");
  const tree = git("write-tree");
  const linked = git("commit-tree", tree, "-p", "HEAD", "-m", "link");
  git("restore", "--staged", "incoming-link");
  fails(/type|link/i, "plan", linked);
  assert.equal(read(repo, draft), "other\n2\n3\n4\n5\n");
});

test("a failed ref update restores files and the index while retaining recovery evidence", t => {
  const { repo, ok, git, write, fails } = fixture(t);
  const { directory, sha256, head } = ok("plan", "feature");
  const before = git("status", "--porcelain");
  write(".git/refs/heads/main.lock", "busy");
  fails(/restored/i, "apply", directory, sha256);
  assert.equal(git("rev-parse", "HEAD"), head);
  assert.equal(read(repo, draft), read(directory, "original", draft));
  assert.equal(read(repo, "old.md"), "renamed\n");
  assert.equal(git("show", ":docs/1.md"), "staged");
  assert.equal(git("status", "--porcelain"), before);
});

test("checkout errors identify possible partial writes and the saved index without advancing HEAD", t => {
  const { repo, ok, git, write, fails } = fixture(t);
  const { directory, sha256, head } = ok("plan", "feature");
  const before = git("ls-files", "--stage");
  write(".git/info/attributes", "new.md filter=reject\n");
  git("config", "filter.reject.smudge", "exit 1");
  git("config", "filter.reject.required", "true");
  fails(/partial.*apply-.*index\.original/i, "apply", directory, sha256);
  assert.equal(git("rev-parse", "HEAD"), head);
  assert.equal(git("ls-files", "--stage"), before);
  assert.equal(read(repo, draft), read(directory, "original", draft));
});

test("apply rejects stale files, a changed index, changed incoming ref, a lock and tampered evidence", t => {
  const { git, ok, fails, write, repo } = fixture(t);
  const { directory, sha256, head, target } = ok("plan", "feature");
  const args = ["apply", directory, sha256];
  write("docs/9.md", "new edit\n");
  fails(/changed/i, ...args);
  write("docs/9.md", "draft 9\n");
  git("add", "docs/2.md");
  fails(/changed/i, ...args);
  git("restore", "--staged", "docs/2.md");
  git("branch", "-f", "feature", "main");
  fails(/fast-forward/i, ...args);
  git("branch", "-f", "feature", target);
  write(".git/index.lock", "busy");
  fails(/index.lock/, ...args);
  assert.equal(read(repo, ".git/index.lock"), "busy");
  rmSync(join(repo, ".git/index.lock"));
  writeFileSync(join(directory, "result", draft), "tampered");
  fails(/backup/i, ...args);
  writeFileSync(join(directory, "manifest.json"), '{"files":[{"path":"../outside"}]}');
  fails(/manifest/i, ...args);
  assert.equal(git("rev-parse", "HEAD"), head);
  assert.equal(read(repo, draft), "1\n2\n3\n4\nlocal\n");
});

test("preflight protects ignored and untracked collisions and refuses in-progress Git operations", t => {
  const { git, fails, write, repo } = fixture(t);
  write("new.md", "private data\n");
  fails(/overwrite/i, "plan", "feature");
  write(".git/info/exclude", "new.md\n");
  fails(/overwrite/i, "plan", "feature");
  assert.equal(read(repo, "new.md"), "private data\n");
  rmSync(join(repo, "new.md"));
  write(".git/MERGE_HEAD", git("rev-parse", "feature"));
  fails(/progress/i, "plan", "feature");
});

test("conflicts require an explicit resolution outside the worktree and verify detects drift", t => {
  const { repo, git, ok, fails } = fixture(t, "1\n2\n3\n4\nincoming\n");
  const { directory, sha256, conflicts } = ok("plan", "feature");
  assert.deepEqual(conflicts, ["result/" + draft]);
  const args = [directory, sha256];
  const result = join(directory, conflicts[0]);
  fails(/conflict/i, "apply", ...args);
  assert.equal(read(repo, draft), "1\n2\n3\n4\nlocal\n");
  writeFileSync(result, "keep both\n");
  ok("apply", ...args);
  assert.equal(read(repo, draft), "keep both\n");
  ok("verify", ...args);
  git("add", draft);
  fails(/index/i, "verify", ...args);
  git("restore", "--staged", draft);
  git("push", "-q", "origin", "HEAD:refs/heads/other");
  git("commit", "--allow-empty", "-qm", "another commit");
  fails(/HEAD/i, "verify", ...args);
  git("push", "-q", "origin", "main");
  git("reset", "--soft", "feature");
  fails(/upstream/i, "verify", ...args);
  writeFileSync(join(directory, "original", draft), "tampered");
  fails(/backup/i, "verify", ...args);
});

test("unrelated renames and autocrlf preserve the draft line endings", t => {
  const { repo, ok, git, write } = fixture(t);
  git("config", "core.autocrlf", "true");
  write(draft, "1\r\n2\r\n3\r\n4\r\nlocal\r\n");
  const { directory, sha256, conflicts } = ok("plan", "feature");
  assert.deepEqual(conflicts, []);
  ok("apply", directory, sha256);
  assert.equal(read(repo, draft), "new\r\n2\r\n3\r\n4\r\nlocal\r\n");
  assert.equal(read(repo, "renamed.md"), "renamed\r\n");
});

test("apply fast-forwards, preserves staged and unstaged drafts and only reads the upstream", t => {
  const { git, repo, ok, write } = fixture(t);
  write(draft, "1\n2\n3\nstaged\n5\n");
  git("add", draft);
  write(draft, "1\n2\n3\nstaged\nlocal\n");
  const base = git("rev-parse", "HEAD");
  const target = git("rev-parse", "feature");
  const { directory, sha256 } = ok("plan", "feature");
  ok("apply", directory, sha256);
  assert.equal(git("rev-parse", "HEAD"), target);
  assert.equal(read(repo, draft), "new\n2\n3\nstaged\nlocal\n");
  assert.equal(git("show", ":" + draft), "new\n2\n3\nstaged\n5");
  assert.equal(git("show", ":docs/1.md"), "staged");
  assert.equal(git("show", ":new.md"), "incoming");
  assert.equal(read(repo, "new.md"), "incoming\n");
  for (let i = 1; i <= 9; i++) assert.equal(read(repo, "docs/" + i + ".md"), "draft " + i + "\n");
  assert.equal(git("stash", "list"), "");
  assert.equal(git("ls-remote", "origin", "refs/heads/main").split("\t")[0], base);
  assert.equal(ok("verify", directory, sha256).synced, false);
  git("push", "-q", "origin", "main");
  assert.equal(ok("verify", directory, sha256).synced, true);
});
