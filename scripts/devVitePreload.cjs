// Vite 8 在 Windows 上会执行 `net use` 探测映射网络驱动器。
// DSH 沙箱禁止创建该子进程（spawn EPERM），导致加载 vite.config.ts 失败。
// 这里只拦截这一个只读探测并返回空输出，其余 child_process 调用保持原样。
const cp = require("node:child_process");
const mod = require("node:module");

const origExec = cp.exec;
const origExecFile = cp.execFile;

function fakeChild(callback) {
  const child = {
    pid: 0,
    stdout: { on() {}, setEncoding() {} },
    stderr: { on() {}, setEncoding() {} },
    on() {
      return child;
    },
    once(event, fn) {
      return child.on(event, fn);
    },
    kill() {},
    unref() {},
  };
  if (typeof callback === "function") {
    process.nextTick(() => callback(null, "", ""));
  }
  return child;
}

cp.exec = function patchedExec(command, options, callback) {
  if (typeof options === "function") {
    callback = options;
    options = undefined;
  }
  if (typeof command === "string" && /^\s*net\s+use\s*$/i.test(command)) {
    return fakeChild(callback);
  }
  return origExec.call(this, command, options, callback);
};

cp.execFile = function patchedExecFile(file, args, options, callback) {
  if (typeof args === "function") {
    callback = args;
    args = [];
    options = undefined;
  } else if (typeof options === "function") {
    callback = options;
    options = undefined;
  }
  if (
    /^(?:[A-Za-z]:)?[\\/]?(?:Windows[\\/])??(?:System32[\\/])?net(?:\.exe)?$/i.test(String(file)) &&
    Array.isArray(args) &&
    args.length === 1 &&
    /^use$/i.test(args[0])
  ) {
    return fakeChild(callback);
  }
  return origExecFile.call(this, file, args, options, callback);
};

mod.syncBuiltinESMExports();
