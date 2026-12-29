import { spawnSync } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { chmodSync, closeSync, linkSync, lstatSync, mkdirSync, mkdtempSync, openSync,
  readFileSync, realpathSync, renameSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join, resolve, sep } from "node:path";

const root = realpathSync(".");
const sha = data => createHash("sha256").update(data).digest("hex");
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^GIT_/i.test(key)));
Object.assign(env, { GIT_OPTIONAL_LOCKS: "0", GIT_TERMINAL_PROMPT: "0", GIT_LITERAL_PATHSPECS: "1" });

function check(ok, error) {
  if (!ok) throw new Error(error);
}

function run(args, options = {}) {
  const result = spawnSync("git", ["-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null",
    "--no-replace-objects", ...args], { windowsHide: true, maxBuffer: 64 << 20, env, ...options });
  // Git errors may contain authenticated URLs or other sensitive data.
  check(result.status === 0 || (args[0] === "merge-file" && result.status > 0 && result.status < 128),
    "git " + args[0] + " failed");
  return result;
}
const git = (...args) => run(args).stdout.toString().trimEnd();
const records = (...args) => git(...args).split("\0").filter(Boolean);
const entry = (path, base = root) => {
  let file = base;
  for (const part of path.split("/")) {
    check(part && !/[\\:\x00-\x1f\ufffd]|[. ]$|^(\.git|git~1)$/i.test(part), "Unsafe path: " + path);
    file = join(file, part);
    const stat = lstatSync(file, { throwIfNoEntry: false });
    check(!stat || (file === join(base, path) ? stat.isFile() && stat.nlink === 1 : stat.isDirectory()),
      "Link or unsupported file type: " + path);
  }
  return file;
};
const read = (base, path) => readFileSync(entry(path, base));
function save(base, path, data) {
  const file = entry(path, base);
  mkdirSync(dirname(file), { recursive: true, mode: 0o700 });
  writeFileSync(file, data, { flag: "wx", mode: 0o600 });
  return sha(data);
}

function upstream(branch) {
  const [remote, ref] = git("for-each-ref", "--format=%(upstream:remotename) %(upstream:remoteref)", branch).split(" ");
  check(/^[\w][\w.-]*$/.test(remote) && ref?.startsWith("refs/heads/"), "Configure a remote upstream");
  const tip = git("ls-remote", "--exit-code", "--refs", remote, ref).split("\t")[0];
  check(/^[0-9a-f]{40,64}$/.test(tip), "Missing remote commit");
  return { remote, ref, tip };
}

function index(environment = env) {
  const entries = run(["ls-files", "-v", "--stage", "-z"], { env: environment });
  return new Map(entries.stdout.toString().split("\0").filter(Boolean).map(line => {
    const match = line.match(/^H (100(?:644|755)) ([a-f0-9]+) 0\t(.*)$/s);
    check(match, "Unsupported index: sparse, ignored, unmerged or non-regular file");
    return [match[3], match[1] + " " + match[2]];
  }));
}

const checksum = entries => sha(JSON.stringify([...entries].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)));

function snapshot(ref) {
  const gitDir = git("rev-parse", "--absolute-git-dir");
  for (const name of ["MERGE_HEAD", "REBASE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-apply", "rebase-merge", "sequencer"]) {
    check(!lstatSync(join(gitDir, name), { throwIfNoEntry: false }), "Git operation in progress: " + name);
  }
  const branch = git("symbolic-ref", "HEAD");
  const head = git("rev-parse", "HEAD");
  const target = git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}");
  check(head !== target && git("merge-base", head, target) === head, "Only fast-forward merges are supported");
  const upstreamRef = upstream(branch);
  const staged = index();
  const changes = records("diff", "--raw", "-z", "--no-renames", "--no-ext-diff", head, target, "--");
  const incoming = new Map();
  for (let i = 0; i < changes.length; i += 2) {
    const [details, path] = changes.slice(i, i + 2);
    const [oldMode, mode, , , status] = details.slice(1).split(" ");
    check(["M", "A", "D"].includes(status) && (status === "D" || /^100(644|755)$/.test(mode)) &&
      (status !== "M" || mode === oldMode), "Unsupported incoming type or mode: " + path);
    const stat = lstatSync(entry(path), { throwIfNoEntry: false });
    check(status !== "A" || !stat, "Incoming file would overwrite a local file: " + path);
    incoming.set(path, status);
  }
  const files = records("status", "--porcelain=v1", "-z", "-uall", "--no-renames").map(line => {
    const status = line.slice(0, 2);
    const path = line.slice(3);
    const file = entry(path);
    check([" M", "M ", "MM", "??", "A ", "AM", " D", "D "].includes(status), "Unsupported change: " + path);
    const overlap = incoming.has(path);
    check(!overlap || (incoming.get(path) === "M" && [" M", "M ", "MM"].includes(status)), "Collision: " + path);
    return { path, status, overlap, mode: staged.get(path)?.split(" ")[0],
      sha256: lstatSync(file, { throwIfNoEntry: false }) ? sha(readFileSync(file)) : null };
  });
  check(new Set(files.map(file => file.path)).size === files.length, "Ambiguous delete and add");
  return { root, branch, head, ref, target, upstream: upstreamRef, files, indexHash: checksum(staged) };
}

function merge(directory, path, local, base, incoming) {
  for (const bytes of [local, base, incoming]) check(!bytes.includes(0), "Binary overlap: " + path);
  // Git blobs typically use LF, even for a CRLF worktree. Preserve local bytes.
  const crlf = local.includes("\r\n");
  check(!crlf || !/(?<!\r)\n/.test(local.toString("latin1")), "Mixed line endings: " + path);
  const paths = [local, base, incoming].map((bytes, i) => {
    const name = ["local", "base", "incoming"][i] + "/" + path;
    save(directory, name, Buffer.from(bytes.toString("latin1").replace(/\r?\n/g, crlf ? "\r\n" : "\n"), "latin1"));
    return join(directory, name);
  });
  return run(["merge-file", "--diff3", "-p", "-L", "local", "-L", "base", "-L", "incoming", ...paths]);
}

function plan(ref) {
  const state = snapshot(ref);
  const parent = realpathSync(tmpdir());
  check(parent !== root && !parent.startsWith(root + sep), "Temporary directory inside repository");
  const directory = mkdtempSync(join(parent, "takeone-merge-"));
  try {
    return preview(state, directory);
  } catch (error) {
    throw new Error(error.message + ". Incomplete preview, do not apply. Inspect: " + directory);
  }
}

function preview(state, directory) {
  const conflicts = [];
  for (const file of state.files) {
    const { path, status, sha256 } = file;
    const work = sha256 && read(root, path);
    if (work) check(save(directory, "original/" + path, work) === sha256, "File changed: " + path);
    if (status[0] === "M" || status[0] === "A") {
      file.staged = save(directory, "staged/" + path, run(["cat-file", "blob", ":" + path]).stdout);
    }
  }
  for (const file of state.files.filter(item => item.overlap)) {
    const { path } = file;
    const work = read(directory, "original/" + path);
    const base = run(["cat-file", "blob", state.head + ":" + path]).stdout;
    const incoming = run(["cat-file", "blob", state.target + ":" + path]).stdout;
    let oldStage = base;
    let newStage = incoming;
    if (file.staged) {
      oldStage = read(directory, "staged/" + path);
      const staged = merge(directory, "index/" + path, oldStage, base, incoming);
      check(!staged.status, "Staged conflict: " + path);
      newStage = staged.stdout;
      file.newStage = save(directory, "merged-index/" + path, newStage);
    }
    const result = merge(directory, path, work, oldStage, newStage);
    file.result = save(directory, "result/" + path, result.stdout);
    if (result.status) conflicts.push("result/" + path);
  }
  const manifest = { ...state, directory, conflicts, expectedIndex: expectedIndex(state, directory) };
  const sha256 = save(directory, "manifest.json", JSON.stringify(manifest, null, 2));
  return { ...manifest, sha256 };
}

function load(directory, digest, applying) {
  check(directory === realpathSync(directory) && basename(directory).startsWith("takeone-merge-") &&
    directory !== root && !directory.startsWith(root + sep), "Use the original absolute directory");
  const data = read(directory, "manifest.json");
  check(sha(data) === digest, "Manifest SHA-256 mismatch");
  const state = JSON.parse(data);
  check(state.root === root && state.directory === directory, "Wrong repository or directory");
  for (const file of state.files) {
    if (state.conflicts.includes("result/" + file.path)) {
      const bytes = read(directory, "result/" + file.path);
      check(sha(bytes) !== file.result && !bytes.includes(0) && !/^(?:<<<<<<<|\|\|\|\|\|\|\||=======|>>>>>>>)/m.test(bytes.toString()),
        "Resolve conflict in result/" + file.path);
      file.result = applying ? sha(bytes) : sha(read(directory, "accepted/" + file.path));
    }
    for (const [folder, hash] of [["original", file.sha256], ["staged", file.staged], ["merged-index", file.newStage], ["result", file.result]]) {
      if (hash) check(sha(read(directory, folder + "/" + file.path)) === hash, "Backup mismatch: " + folder + "/" + file.path);
    }
  }
  return state;
}

function expectedIndex({ target, files }, directory) {
  const expected = new Map(records("ls-tree", "-rz", target).map(line => {
    const [mode, , oid] = line.slice(0, line.indexOf("\t")).split(" ");
    return [line.slice(line.indexOf("\t") + 1), mode + " " + oid];
  }));
  for (const file of files) {
    const { path, status } = file;
    if (status[0] === "D") expected.delete(path);
    if (file.staged) {
      const input = read(directory, (file.newStage ? "merged-index/" : "staged/") + path);
      const hash = run(["hash-object", "--stdin"], { input }).stdout.toString().trim();
      expected.set(path, file.mode + " " + hash);
    }
  }
  return checksum(expected);
}

function verify(state) {
  const { branch, target, files } = state;
  check(git("symbolic-ref", "HEAD") === branch && git("rev-parse", "HEAD") === target, "HEAD mismatch");
  check(state.expectedIndex === checksum(index()), "Index mismatch");
  for (const file of files) {
    const actual = lstatSync(entry(file.path), { throwIfNoEntry: false }) ? sha(read(root, file.path)) : null;
    check(actual === (file.result ?? file.sha256), "Worktree mismatch: " + file.path);
  }
  const { remote, ref, tip } = upstream(branch);
  check(remote === state.upstream.remote && ref === state.upstream.ref &&
    [target, state.upstream.tip].includes(tip), "Unexpected upstream commit");
  return { head: target, remote, ref, tip, synced: target === tip };
}

// Capture the last writer before installing the result. A new file at the
// original name makes link() fail instead of overwriting a concurrent edit.
function replace(path, data, before, after) {
  const file = entry(path);
  const temp = file + ".merge-" + randomUUID();
  const prior = temp + ".prior";
  check(sha(data) === after && sha(readFileSync(file)) === before, "Changed during merge: " + path);
  writeFileSync(temp, data, { flag: "wx", mode: 0o600 });
  try {
    chmodSync(temp, lstatSync(file).mode);
    renameSync(file, prior);
    try {
      check(sha(readFileSync(prior)) === before, "Changed during merge: " + path);
      linkSync(temp, file);
    } catch (error) {
      linkSync(prior, file);
      unlinkSync(prior);
      throw error;
    }
    check(sha(readFileSync(prior)) === before, "Concurrent edit retained at " + prior);
    unlinkSync(prior);
  } finally {
    unlinkSync(temp);
  }
}

function apply(state) {
  const { branch, head, ref, target, files, directory } = state;
  const indexPath = resolve(git("rev-parse", "--git-path", "index"));
  const lock = indexPath + ".lock";
  const scratch = mkdtempSync(join(directory, "apply-"));
  const alternate = join(scratch, "index");
  const alternateEnv = { ...env, GIT_INDEX_FILE: alternate };
  const withIndex = args => run(args, { env: alternateEnv });
  const overlaps = files.filter(file => file.overlap);
  function checkout(from, to) {
    if (overlaps.length) withIndex(["restore", "--staged", "--source=" + to, "--", ...overlaps.map(file => file.path)]);
    withIndex(["read-tree", "-m", "-u", from, to]);
  }
  const installed = [];
  let checkoutState = "pending";
  let advanced = false;
  let committed = false;
  const descriptor = openSync(lock, "wx");
  try {
    const current = snapshot(ref);
    for (const key of ["branch", "head", "target", "upstream", "indexHash"]) {
      check(JSON.stringify(current[key]) === JSON.stringify(state[key]), "Changed since plan: " + key);
    }
    check(current.files.length === files.length && current.files.every((file, i) =>
      Object.keys(file).every(key => file[key] === files[i][key])), "Changed since plan: worktree");
    for (const path of state.conflicts) {
      save(directory, "accepted/" + path.slice("result/".length), read(directory, path));
    }
    const originalIndex = readFileSync(indexPath);
    save(scratch, "index.original", originalIndex);
    save(scratch, "index", originalIndex);
    // Tell the two-tree merge to carry overlapping work files through unchanged.
    checkoutState = "writing";
    checkout(head, target);
    checkoutState = "complete";
    for (const { path, mode, newStage, sha256, result } of overlaps) {
      if (newStage) {
        const input = read(directory, "merged-index/" + path);
        check(sha(input) === newStage, "Changed stage: " + path);
        const oid = run(["hash-object", "-w", "--stdin"], { input }).stdout.toString().trim();
        withIndex(["update-index", "--cacheinfo", mode, oid, path]);
      }
      replace(path, read(directory, "result/" + path), sha256, result);
      installed.push({ path, sha256, result });
    }
    check(state.expectedIndex === checksum(index(alternateEnv)), "Unexpected merged index");
    writeFileSync(descriptor, readFileSync(alternate));
    check(git("symbolic-ref", "HEAD") === branch, "Branch changed");
    git("update-ref", "-m", "protectMerge: fast-forward", branch, target, head);
    advanced = true;
    renameSync(lock, indexPath);
    committed = true;
  } catch (error) {
    if (checkoutState === "pending") throw new Error(error.message + ". Review git status before retrying. Backup: " + directory);
    if (checkoutState === "writing") {
      throw new Error(error.message + ". Possible partial checkout. Inspect git status, original/, staged/ and " +
        join(scratch, "index.original") + " before recovery. Do not reset or reapply.");
    }
    try {
      if (advanced) git("update-ref", branch, head, target);
      check(git("rev-parse", "HEAD") === head, "HEAD changed");
      for (const { path, sha256, result } of installed) {
        replace(path, read(directory, "original/" + path), result, sha256);
      }
      checkout(target, head);
    } catch {
      throw new Error(error.message + ". Recovery incomplete. Inspect git status, original/, staged/ and " + scratch);
    }
    throw new Error(error.message + ". Restored worktree. Review git status and re-plan. Backup: " + directory);
  } finally {
    closeSync(descriptor);
    if (!committed) unlinkSync(lock);
  }
}

try {
  const [command, arg, digest, ...extra] = process.argv.slice(2);
  check(realpathSync(git("rev-parse", "--show-toplevel")) === root, "Run at repository root");
  check(arg && !extra.length && (command === "plan" ? !digest : ["apply", "verify"].includes(command) && digest),
    "Usage: plan <ref> | apply|verify <directory> <sha256>");
  if (command === "apply") apply(load(arg, digest, true));
  const result = command === "plan" ? plan(arg) : verify(load(arg, digest, false));
  console.log(JSON.stringify(result, null, 2));
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
