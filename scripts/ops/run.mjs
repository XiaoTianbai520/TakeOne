import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { parseEnv } from "node:util";
import { chromium } from "@playwright/test";

function run(command, args, input, env = process.env) {
  const maven = command === "mvn";
  const result = spawnSync(maven ? process.execPath : command,
    maven ? ["scripts/maven.mjs", ...args] : args, {
    env: maven && process.platform === "win32" ? { ...env, TAKEONE_OPS_MAVEN: "1" } : env,
    input, encoding: "utf8", timeout: 300000, windowsHide: true,
  });
  if (maven && result.error?.code === "ETIMEDOUT") {
    throw new Error("mvn timed out after 300 seconds including the worktree lock wait");
  }
  if (result.stdout && !maven) console.log(result.stdout.trim());
  if (result.status !== 0) throw new Error(command + " failed " + result.status);
  return result.stdout;
}

async function browserCheck(origins) {
  const browser = await chromium.launch().catch(() => chromium.launch({ channel: "msedge" }));
  try {
    for (const origin of origins) {
      const page = await browser.newPage();
      let errors = 0;
      page.on("pageerror", () => errors++);
      page.on("response", r => {
        if (r.status() >= 400 && r.status() !== 401) errors++;
      });
      const response = await page.goto(origin + "/#/home", { waitUntil: "domcontentloaded" });
      await page.locator("input[type=password]").first().waitFor({ state: "visible" });
      const ok = await page.evaluate(async () => {
        const bootstrap = await (await fetch("/api/auth/bootstrap")).json();
        return bootstrap.code === 200 && bootstrap.data.hasUsers && bootstrap.data.allowRegistration &&
          (await fetch("/api/settings/get")).status === 401 &&
          (await fetch("/api/skills/get")).status === 401;
      });
      if (response.status() !== 200 || !ok || errors) throw new Error("browser check failed");
      console.log(origin, "login, registration and auth OK");
      await page.close();
    }
  } finally {
    await browser.close();
  }
}

function storageCheck(mode, ...args) {
  const config = parseEnv(readFileSync(".env.local", "utf8"));
  const env = { ...process.env };
  for (const key of ["STORAGE_ENDPOINT", "STORAGE_BUCKET", "STORAGE_ACCESS_KEY", "STORAGE_SECRET_KEY",
    ...(["compat", "data"].includes(mode) ? ["DB_URL", "DB_USERNAME", "DB_PASSWORD"] : [])]) {
    const name = "TOONFLOW_" + key;
    if (!config[name]) throw new Error("missing " + name);
    env[name] = config[name];
  }
  if (mode === "compat") {
    env.TOONFLOW_STORAGE_KEY_PREFIX = config.TOONFLOW_STORAGE_KEY_PREFIX ?? "";
    env.TOONFLOW_STORAGE_REGION = config.TOONFLOW_STORAGE_REGION ?? "us-east-1";
    env.TOONFLOW_STORAGE_PATH_STYLE = config.TOONFLOW_STORAGE_PATH_STYLE ?? "true";
    run("mvn", ["-q", "-f", "apps/server/pom.xml", "clean", "package", "-DskipTests"]);
    return run("java", ["-jar", "apps/server/target/server-1.0.0-SNAPSHOT.jar", "--check-compat"], undefined, env);
  }
  const directory = mkdtempSync(join(tmpdir(), "takeone-ops-"));
  try {
    const path = join(directory, "classpath");
    run("mvn", ["-q", "-f", "apps/server/pom.xml", "dependency:build-classpath",
      "-Dmdep.outputFile=" + path, "-DincludeScope=runtime"]);
    writeFileSync(path + ".args", '-cp "' + readFileSync(path, "utf8").trim().replaceAll("\\", "/") + '"');
    run("java", ["@" + path + ".args", "scripts/ops/StorageCheck.java", mode, ...args], undefined, env);
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

function main(mode) {
  if (mode === "data" || mode === "compat") return storageCheck(mode);
  if (!["status", "preflight", "verify"].includes(mode)) throw new Error("unknown operation");
  const host = run("ssh", ["-o", "BatchMode=yes", "myServer", "bash", "-s", "--", mode],
    readFileSync("scripts/ops/host.sh", "utf8").replaceAll("\r", ""));
  if (mode !== "verify") return;
  const url = host.match(/^public=(https:\/\/[a-z0-9-]+(?:\.[a-z0-9-]+)*\.cpolar\.top)$/m)?.[1];
  if (!url || !host.includes("release=" + run("git", ["rev-parse", "HEAD"]).trim())) {
    throw new Error("check tunnel and deployed revision");
  }
  return browserCheck(["http://192.168.1.102", url]).then(() => storageCheck(mode, url));
}

try {
  await main(process.argv[2]);
} catch (error) {
  console.error("TakeOne", process.argv[2], error.message.split("\n")[0]);
  process.exitCode = 1;
}
