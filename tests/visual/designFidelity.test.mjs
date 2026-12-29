import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { once } from "node:events";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { capture, launchBrowser, captureLocalScene } from "../../scripts/design-fidelity/capture.mjs";
import { compare } from "../../scripts/design-fidelity/compare.mjs";

test("真实浏览器能识别 1% 以内的关键视觉变化，并将缺失的控件列入差异", async t => {
  const dir = mkdtempSync(join(tmpdir(), "browser-fidelity-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage({ viewport: { width: 800, height: 600 }, reducedMotion: "reduce" });
  await page.setContent('<html data-theme="dark"><button style="width:40px;height:25px">OK</button></html>');
  const targets = { 确认: page.getByRole("button", { name: "OK" }) };
  const save = name => capture(page, join(dir, name), "dark", targets);
  await save("ref");
  const evaluate = () => compare(join(dir, "ref"), join(dir, "actual"), join(dir, "out"));
  await save("actual");
  assert.equal(evaluate().passed, true);
  await page.addStyleTag({ content: "button { padding-left: 3px; color: red; transform: translateX(4px) }" });
  await save("actual");
  const result = evaluate();
  assert.ok(result.ratio > 0 && result.ratio < 0.01);
  assert.equal(result.passed, false);
  assert.ok(result.differences.some(d => d.property === "color"));
  assert.ok(result.differences.some(d => d.property === "paddingLeft"));
  assert.ok(result.differences.some(d => d.property === "x"));
  const report = await browser.newPage();
  report.setDefaultTimeout(3000);
  await report.goto(pathToFileURL(join(dir, "out", "index.html")).href);
  const click = name => report.getByRole("button", { name, exact: true }).click();
  await click("叠加滑动");
  await report.getByRole("slider").press("ArrowLeft");
  assert.equal(await report.getByRole("slider").inputValue(), "49");
  await click("差异图");
  assert.equal(await report.getByRole("img", { name: "差异像素" }).isVisible(), true);
  await click("位置与尺寸");
  assert.equal(await report.getByRole("cell", { name: "x", exact: true }).isVisible(), true);
  assert.equal(await report.getByRole("cell", { name: "color" }).isVisible(), false);
  await click("样式");
  assert.equal(await report.getByRole("cell", { name: "color" }).isVisible(), true);
  for (const css of ["opacity:0", "width:0;height:0;overflow:hidden"]) {
    await page.setContent('<div style="' + css + '"><button style="width:40px;height:25px">OK</button></div>');
    await save("actual");
    assert.equal(evaluate().differences[0]?.property, "可见性", css);
  }
  await page.setContent("<main>empty</main>");
  await save("actual");
  assert.equal(evaluate().passed, false);
  assert.match(readFileSync(join(dir, "out", "index.html"), "utf8"), /缺失或不可见/);
});

test("静态预览采集不发送业务请求，缺图时明确失败", async t => {
  const dir = mkdtempSync(join(tmpdir(), "preview-fidelity-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const requests = [];
  const server = createServer((req, res) => {
    requests.push(req.method + " " + req.url);
    res.setHeader("Content-Type", "text/html");
    if (req.url === "/missing") return res.end('<h1>Preview</h1><img src="/missing.png">');
    res.end('<h1>Preview</h1><script>Promise.allSettled([fetch("/api/read"),' +
      'fetch("/api/save",{method:"POST"})]).then(()=>document.body.id="ready")</script>');
  });
  server.listen(0, "127.0.0.1");
  t.after(() => server.close());
  await once(server, "listening");
  const file = join(dir, "scene.json");
  const run = (path, ready) => {
    writeFileSync(file, JSON.stringify({ url: "http://127.0.0.1:" + server.address().port + path, ready,
      targets: { title: "h1" }, theme: "light", width: 800, height: 600 }));
    return captureLocalScene(file, dir);
  };
  const stem = await run("/", "#ready");
  assert.equal(JSON.parse(readFileSync(stem + ".json", "utf8")).environment.width, 800);
  assert.ok(!requests.some(req => req.includes("/api/") || req.startsWith("POST")));
  await assert.rejects(run("/missing", "h1"), /图片/);
});
