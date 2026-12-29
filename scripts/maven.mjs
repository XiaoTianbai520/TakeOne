import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdirSync } from "node:fs";
import { constants } from "node:os";
import { join } from "node:path";

// Keep cmd metacharacters inside quotes through mvn.cmd's %* expansion.
// The Windows argv parser consumes doubled quotes and backslashes before quotes.
function windowsArgument(arg) {
  if (/[\r\n]/.test(arg)) throw new Error("mvn.cmd cannot accept multiline arguments");
  return '"' + arg.replace(/(\\*)"/g, '$1$1""').replace(/\\+$/, "$&$&") + '"';
}

const args = process.argv.slice(2);
// Never unlink this file. The kernel releases the lock when the last handle closes,
// even after a crash. Keep it outside target so clean cannot replace the locked file.
const directory = join(import.meta.dirname, "..", ".tmp");
mkdirSync(directory, { recursive: true });
const lock = join(directory, "maven.lock");
const child = process.platform === "win32"
  ? spawn("powershell.exe", ["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
      "-File", join(import.meta.dirname, "maven.ps1"), lock, String(process.pid)], {
      stdio: "inherit", windowsHide: true,
      env: { ...process.env, TAKEONE_MAVEN_ARGS: args.map(windowsArgument).join(" ") },
    })
  : spawn("sh", ["-ec", `
      exec 9>>"$1"
      shift
      if ! flock -n 9; then
        echo '[maven] waiting for another build in this worktree' >&2
        flock 9
      fi
      # Skip the build if the caller disappeared while waiting.
      kill -0 "$0" || exit 130
      exec mvn "$@"
    `, String(process.pid), lock, ...args], { stdio: "inherit" });
if (process.platform !== "win32") {
  for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"]) {
    process.on(signal, () => child.kill(signal));
  }
}
const [code, signal] = await once(child, "exit");
process.exitCode = code ?? 128 + constants.signals[signal];
