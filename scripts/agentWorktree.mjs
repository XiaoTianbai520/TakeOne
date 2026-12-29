import { execFileSync, spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { once } from "node:events";
import {
  closeSync, constants, copyFileSync, existsSync, lstatSync, mkdirSync, openSync, readdirSync,
  readFileSync, readSync, realpathSync, renameSync, rmdirSync, rmSync, writeFileSync,
} from "node:fs";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { parseArgs } from "node:util";

const repo = process.cwd();
const store = join(repo, ".git", "agent-worktrees");
const root = repo + ".agents";

function requireThat(condition, message) {
  if (!condition) throw new Error(message);
}

function git(cwd, ...args) {
  return execFileSync("git", ["--no-replace-objects", "-c", "core.fsmonitor=false", "-c", "core.longpaths=true", ...args], {
    cwd, windowsHide: true, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], maxBuffer: 64 * 1024 * 1024,
  }).trimEnd();
}

// Never accept a tree path from a ticket. Reject links even when their targets exist.
function directory(path, create = false) {
  if (create) {
    // Different tickets may initialize a shared directory simultaneously.
    // Accept an existing entry only after the same directory and link checks.
    try {
      mkdirSync(path);
    } catch (error) {
      if (error.code !== "EEXIST") throw error;
    }
  }
  requireThat(lstatSync(path).isDirectory() && realpathSync.native(path) === path, "unsafe directory: " + path);
  return path;
}

function ticket(id) {
  requireThat(typeof id === "string" && /^[a-z0-9][a-z0-9_-]{0,63}$/.test(id)
    && !/^(con|prn|aux|nul|com\d|lpt\d)$/.test(id), "invalid ticket id");
  return join(store, id + ".json");
}

function read(id) {
  const path = ticket(id);
  requireThat(lstatSync(path).isFile(), "unsafe ticket");
  const issue = JSON.parse(readFileSync(path, "utf8"));
  requireThat(issue.id === id && issue.tree === join(root, "trees", id) && issue.branch === "agent/" + id, "invalid ticket");
  return issue;
}

function save(issue) {
  const path = ticket(issue.id);
  const temp = path + "." + randomUUID();
  writeFileSync(temp, JSON.stringify(issue, null, 2), { flag: "wx" });
  renameSync(temp, path);
  return issue;
}

function commit(branch) {
  requireThat(/^[a-zA-Z0-9_][a-zA-Z0-9_./-]*$/.test(branch), "invalid branch");
  git(repo, "check-ref-format", "--branch", branch);
  return git(repo, "rev-parse", "--verify", "refs/heads/" + branch + "^{commit}");
}

function ancestor(from, to, message) {
  requireThat([from, to].every(value => /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/.test(value)), "expected full SHA");
  try {
    git(repo, "merge-base", "--is-ancestor", from, to);
  } catch {
    throw new Error(message);
  }
}

function planned(id, depends) {
  const deps = depends === undefined ? [] : [...new Set(depends.split(","))];
  for (const dep of deps) requireThat(dep !== id && existsSync(ticket(dep)), "unknown dependency: " + dep);
  return { id, tree: join(root, "trees", id), branch: "agent/" + id, depends: deps, state: "planned" };
}

function status(id) {
  const issue = read(id);
  return { ...issue, blockedBy: issue.depends.filter(dep => !read(dep).merge) };
}

function create(issue, { base = "main", expect }) {
  const { tree, branch } = issue;
  const baseline = commit(base);
  requireThat(expect === undefined || expect === baseline, "baseline mismatch: " + baseline);
  for (const dep of issue.depends) {
    const { merge } = read(dep);
    requireThat(merge, "blocked by " + dep);
    ancestor(merge.tip, baseline, "dependency missing from baseline: " + dep);
  }
  directory(root, true);
  directory(join(root, "trees"), true);
  requireThat(!lstatSync(tree, { throwIfNoEntry: false }), "tree exists");
  git(repo, "worktree", "add", "-b", branch, tree, baseline);
  directory(tree);
  requireThat(git(tree, "rev-parse", "HEAD") === baseline, "unexpected checkout");
  const owner = randomUUID();
  writeFileSync(marker(tree), owner, { flag: "wx" });
  return save({ ...issue, base, baseline, state: "active", owner });
}

// A second checkout reusing the same path and branch is still not ours.
function marker(tree) {
  const admin = directory(resolve(git(tree, "rev-parse", "--absolute-git-dir")));
  requireThat(dirname(admin) === join(repo, ".git", "worktrees") &&
    resolve(readFileSync(join(admin, "gitdir"), "utf8").trimEnd()) === join(tree, ".git"), "wrong git directory");
  return join(admin, "agent-owner");
}

function identity({ tree, branch, owner }) {
  directory(root);
  directory(join(root, "trees"));
  directory(tree);
  requireThat(lstatSync(join(tree, ".git")).isFile(), "wrong worktree");
  const path = marker(tree);
  requireThat(lstatSync(path).isFile() && readFileSync(path, "utf8") === owner, "wrong worktree owner");
  requireThat(git(tree, "symbolic-ref", "HEAD") === "refs/heads/" + branch, "wrong branch");
  return git(tree, "rev-parse", "HEAD");
}

function merged(issue, { target = "main", sha }) {
  const tip = identity(issue);
  const destination = commit(target);
  requireThat(!target.startsWith("agent/"), "invalid merge target");
  sha ??= destination;
  ancestor(tip, sha, "not merged at supplied SHA");
  ancestor(sha, destination, "not merged into target");
  return save({ ...issue, state: "merged", merge: { target, sha, tip } });
}

function hash(path) {
  const digest = createHash("sha256");
  const fd = openSync(path, "r");
  try {
    const buffer = Buffer.allocUnsafe(128 * 1024);
    let length;
    while ((length = readSync(fd, buffer))) digest.update(buffer.subarray(0, length));
    return digest.digest("hex");
  } finally {
    closeSync(fd);
  }
}

const output = /^(?:\.tmp|build|apps\/server\/target|output\/playwright|test-results|playwright-report)(?:\/|$)/;
const vitest = /^apps\/web\/node_modules\/\.vite\/vitest(?:\/[a-f0-9]{40}(?:\/results\.json)?)?$/;
const secret = /^(?:\.env.*|\.git|\.npmrc|\.ssh|\.aws|id_rsa.*|id_ed25519.*|(?:credentials?|secrets?|tokens?|passwords?)(?:\..*)?|.*\.(?:pem|key|pfx|p12|jks))$/i;

function evidence(tree, name, files) {
  const parts = name.split("/");
  requireThat((output.test(name) || vitest.test(name)) &&
    parts.every(part => part && !/[\\:\x00-\x1f]|[. ]$/.test(part) && !secret.test(part)), "unsafe output: " + name);
  const path = join(tree, name);
  const stat = lstatSync(path);
  requireThat(realpathSync.native(path) === path && !stat.isSymbolicLink(), "unsafe output: " + name);
  if (stat.isDirectory()) {
    for (const child of readdirSync(path)) evidence(tree, name + "/" + child, files);
  } else {
    requireThat(!vitest.test(name) || name.endsWith("/results.json"), "unsafe cache: " + name);
    requireThat(stat.isFile() && stat.nlink === 1, "unsafe file: " + name);
    files.add(name);
  }
}

function archive(issue, { file }) {
  identity(issue);
  requireThat(file?.length, "archive requires --file");
  const files = new Set();
  for (const name of file) evidence(issue.tree, name.replaceAll("\\", "/"), files);
  const parent = directory(join(root, "evidence"), true);
  const path = join(directory(join(parent, issue.id), true), randomUUID());
  mkdirSync(path);
  for (const name of files) {
    const to = join(path, name);
    mkdirSync(dirname(to), { recursive: true });
    copyFileSync(join(issue.tree, name), to, constants.COPYFILE_EXCL);
  }
  return save({ ...issue, archives: [...(issue.archives ?? []), { path, count: files.size }] });
}

// Capture identity and nanosecond change times before reading the bytes. Git
// checks tracked files itself but would discard ignored edits during removal.
function version(path) {
  const { dev, ino, mode, nlink, size, mtimeNs, ctimeNs } = lstatSync(path, { bigint: true });
  return [dev, ino, mode, nlink, size, mtimeNs, ctimeNs].join(":");
}

function archived(issue, name, versions) {
  if (!output.test(name) && !vitest.test(name)) return false;
  evidence(issue.tree, name, new Set());
  const source = join(issue.tree, name);
  versions.set(source, version(source));
  const original = hash(source);
  return issue.archives?.some(({ path }) => {
    requireThat(dirname(path) === join(root, "evidence", issue.id), "unsafe archive");
    const copy = join(path, name);
    if (!existsSync(copy) || realpathSync.native(copy) !== copy || !lstatSync(copy).isFile()) return false;
    versions.set(copy, version(copy));
    return hash(copy) === original;
  });
}

// Git normally discards ignored files on worktree removal. Fingerprint only the
// modules produced by our own frozen install, including workspace link targets.
function extras(tree) {
  return git(tree, "ls-files", "--others", "-z").split("\0").filter(Boolean);
}

function dependency(name) {
  return /^(?:(?:apps|packages)\/[^/]+\/)?node_modules\//.test(name) && !vitest.test(name);
}

function moduleDigest(tree, names, versions) {
  const digest = createHash("sha256");
  let count = 0;
  for (const name of names.filter(dependency)) {
    const path = join(tree, name);
    versions?.set(path, version(path));
    const stat = lstatSync(path);
    const target = relative(tree, realpathSync.native(path));
    requireThat(!target.startsWith("..") && !isAbsolute(target) && (stat.isSymbolicLink() || stat.isFile()), "unsafe dependency");
    digest.update(JSON.stringify([name, stat.isSymbolicLink() ? ["link", target] : hash(path)]));
    count++;
  }
  return count ? digest.digest("hex") : undefined;
}

function install(issue) {
  identity(issue);
  const { tree } = issue;
  const packages = [tree];
  for (const folder of ["apps", "packages"]) {
    const parent = join(tree, folder);
    if (!lstatSync(parent, { throwIfNoEntry: false })) continue;
    for (const child of readdirSync(directory(parent), { withFileTypes: true })) {
      requireThat(!child.isSymbolicLink(), "unsafe workspace");
      if (child.isDirectory()) packages.push(join(parent, child.name));
    }
  }
  for (const folder of packages) {
    const path = join(folder, "node_modules");
    if (lstatSync(path, { throwIfNoEntry: false })) directory(path);
  }
  requireThat(moduleDigest(tree, extras(tree)) === issue.install?.digest, "unmanaged dependencies");
  const cache = directory(join(root, "bun-cache"), true);
  execFileSync("bun", ["install", "--frozen-lockfile", "--ignore-scripts", "--backend=copyfile"], {
    cwd: tree, env: { ...process.env, BUN_INSTALL_CACHE_DIR: cache }, windowsHide: true, stdio: ["ignore", 2, 2],
  });
  return save({ ...issue, install: { cache, digest: moduleDigest(tree, extras(tree)) } });
}

function remove(issue) {
  const { tree, merge } = issue;
  try {
    requireThat(identity(issue) === merge.tip, "branch tip changed");
    const names = extras(tree);
    const versions = new Map();
    requireThat(moduleDigest(tree, names, versions) === issue.install?.digest, "unmanaged dependencies");
    for (const name of names) {
      requireThat(dependency(name) || archived(issue, name, versions), "unmanaged file: " + name);
    }
    requireThat(!merge.target.startsWith("agent/"), "invalid merge target");
    ancestor(merge.tip, merge.sha, "merge record changed");
    ancestor(merge.sha, commit(merge.target), "target changed");
    requireThat(git(tree, "ls-files", "-v", "-z").split("\0").every(line => !line || line.startsWith("H ")), "unsafe index");
    git(tree, "diff", "--quiet", "HEAD", "--");
    requireThat(identity(issue) === merge.tip && extras(tree).join("\0") === names.join("\0"), "worktree changed during cleanup");
    for (const [path, before] of versions) {
      requireThat(version(path) === before, "file changed during cleanup: " + path);
    }
    // Remove verified node_modules via Node (extended-length paths on Windows) before git worktree remove.
    const moduleRoots = new Set();
    for (const name of names) {
      const match = /^((?:(?:apps|packages)\/[^/]+\/)?node_modules)\//.exec(name);
      if (match) moduleRoots.add(join(tree, match[1]));
    }
    for (const modDir of moduleRoots) {
      if (lstatSync(modDir, { throwIfNoEntry: false })) {
        directory(modDir);
        rmSync(modDir, { recursive: true, maxRetries: 3 });
      }
    }
    git(repo, "worktree", "remove", tree);
    issue.state = "removed";
    issue.cleanup.state = "done";
  } catch (error) {
    issue.cleanup = { ...issue.cleanup, state: "blocked", error: error.message };
  }
  return save(issue);
}

async function launch(issue) {
  const job = randomUUID();
  let child;
  try {
    // EOF releases the worker only after its PID and job are on disk.
    child = spawn(process.execPath, process.argv.slice(1), {
      env: { ...process.env, TAKEONE_WORKTREE_JOB: job }, detached: true, windowsHide: true,
      stdio: ["pipe", "ignore", "ignore"],
    });
    await once(child, "spawn");
    child.unref();
    return save({ ...issue, cleanup: { state: "running", job, pid: child.pid } });
  } catch (error) {
    save({ ...issue, cleanup: { state: "blocked", job, error: error.message } });
    throw error;
  } finally {
    child?.stdin?.end();
  }
}

function recover(issue, job) {
  const current = issue.cleanup;
  requireThat(job && current?.state === "running" && current.job === job, "invalid running job");
  requireThat(Number.isSafeInteger(current.pid) && current.pid > 0, "unknown worker PID");
  try {
    process.kill(current.pid, 0);
  } catch (error) {
    if (error.code !== "ESRCH") throw error;
    // The worker may have recorded success between the first read and the probe.
    const latest = read(issue.id);
    requireThat(latest.cleanup?.state === "running" && latest.cleanup.job === job
      && latest.cleanup.pid === current.pid, "job already changed");
    return save({ ...latest, cleanup: { ...current, state: "blocked", error: "worker interrupted; inspect before retry" } });
  }
  throw new Error("worker is still alive");
}

function brief(item) {
  return {
    id: item.id,
    state: item.state,
    ...(item.base ? { base: item.base } : {}),
    branch: item.branch,
    ...(item.cleanup
      ? { cleanup: { state: item.cleanup.state, ...(item.cleanup.error ? { error: item.cleanup.error } : {}) } }
      : {}),
    blockedBy: item.blockedBy,
  };
}

async function main() {
  const [action, second, ...rest] = process.argv.slice(2);
  const id = action === "status" && second?.startsWith("-") ? undefined : second;
  const args = action === "status" && second?.startsWith("-") ? [second, ...rest] : rest;
  const actions = {
    plan: { depends: { type: "string" } },
    create: { base: { type: "string" }, expect: { type: "string" }, depends: { type: "string" } },
    status: { brief: { type: "boolean" } },
    merged: { target: { type: "string" }, sha: { type: "string" } },
    cleanup: { wait: { type: "boolean" } },
    recover: { job: { type: "string" } },
    archive: { file: { type: "string", multiple: true } },
    install: {},
  };
  requireThat(Object.hasOwn(actions, action), "expected " + Object.keys(actions).join(", "));
  const { values } = parseArgs({ args, options: actions[action] });
  for (const key of ["GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY"]) {
    requireThat(!(key in process.env), "unset " + key + " before managing worktrees");
  }
  directory(repo);
  directory(join(repo, ".git"));
  requireThat(resolve(git(repo, "rev-parse", "--absolute-git-dir")) === join(repo, ".git"), "run in primary checkout");
  directory(store, true);
  if (action === "status") {
    const out = id !== undefined ? status(id)
      : readdirSync(store).filter(name => name.endsWith(".json")).map(name => status(name.slice(0, -5)));
    return values.brief ? (Array.isArray(out) ? out.map(brief) : brief(out)) : out;
  }
  const job = process.env.TAKEONE_WORKTREE_JOB;
  if (job) {
    requireThat(action === "cleanup" && !process.stdin.isTTY, "invalid worker");
    process.stdin.resume();
    await once(process.stdin, "end");
    // Only this PID can finish the running job. A crash leaves no directory lock.
    const issue = read(id);
    requireThat(issue.state === "merged" && issue.cleanup?.state === "running"
      && issue.cleanup.job === job && issue.cleanup.pid === process.pid, "invalid job");
    return remove(issue);
  }
  const lock = ticket(id) + ".lock";
  mkdirSync(lock);
  try {
    if (action === "plan" || action === "create") {
      const prior = existsSync(ticket(id)) && read(id);
      requireThat(!prior || (action === "create" && prior.state === "planned" && values.depends === undefined), "ticket exists");
      const issue = prior || planned(id, values.depends);
      return action === "plan" ? save(issue) : create(issue, values);
    }
    const issue = read(id);
    if (action === "recover") return recover(issue, values.job);
    requireThat(issue.cleanup?.state !== "running", "busy");
    if (action === "archive") return archive(issue, values);
    if (action === "install") return install(issue);
    if (action === "cleanup") {
      requireThat(issue.state === "merged", "not merged");
      if (values.wait) {
        const running = save({ ...issue, cleanup: { state: "running", job: randomUUID(), pid: process.pid } });
        return remove(running);
      }
      return await launch(issue);
    }
    return merged(issue, values);
  } finally {
    rmdirSync(lock);
  }
}

try {
  const result = await main();
  console.log(JSON.stringify(result, null, 2));
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
