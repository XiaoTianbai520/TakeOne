import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { plan } from "../../scripts/ops/rehearse.mjs";

const fixture = () => JSON.parse(readFileSync("scripts/ops/canvas122.json", "utf8"));

test("离线演练保留原件、类型、文字、视口和边，按 B 方案仅调整相邻工作卡", () => {
  const source = fixture();
  const [pair, media] = plan(source);
  assert.deepEqual(source, fixture());
  assert.deepEqual(plan(source), [pair, media]);
  assert.deepEqual(pair.next.viewport, source.canvases[0].viewport);
  assert.deepEqual(pair.next.nodes[1].position, {x:356, y:39});
  assert.equal(pair.next.nodes[0].data.label, "【角色】向导🌙");
  assert.deepEqual(pair.next.nodes[1].data.mentions, [{sourceId:"role",start:0,end:"@【角色】向导🌙".length}]);
  assert.equal(pair.bodies[0].text, "原文\n保留换行");
  assert.equal(media.next.nodes[2].data.prompt, "  天空\n");
  assert.equal(media.next.nodes[2].data.modelId, "picture");
  assert.equal(media.next.nodes[3].data.modelId, undefined);
  assert.equal(media.next.nodes[3].data.prompt, "出发 @海报");
  assert.equal(media.unavailable, 1);
  assert.equal(media.images.length, 1);
});

test("无法唯一恢复的旧结构、正文、结果和关系必须阻断整批", () => {
  for (const change of [
    f => f.canvases[0].nodes[0].data.kind = "unknown",
    f => f.canvases[0].nodes[0].parentNode = "group",
    f => f.canvases[1].nodes[2].data.candidates = [],
    f => f.canvases[1].nodes[2].data.promptModel = [[{type:"Write", text:"different"}]],
    f => f.canvases[1].nodes[2].data.promptModel = [[{type:"Write", text:"  天空\n", reference:"orphan"}]],
    f => f.canvases[1].nodes[2].data.promptModel = false,
    f => f.canvases[1].nodes[2].data.model = "",
    f => f.canvases[1].nodes[2].data.prompt = null,
    f => f.canvases[1].nodes[2].position.x = "20",
    f => f.canvases[1].viewport.zoom = 0,
    f => f.canvases[1].edges[0].source = "removed",
    f => f.canvases[1].edges[0].targetHandle = "unmapped",
    f => f.canvases[1].nodes[2].data.outputs.image.candidates = [],
    f => f.canvases[0].edges.push({...f.canvases[0].edges[0],id:"duplicate"}),
    f => f.documents = {},
    f => f.images = {}
  ]) {
    const source = fixture();
    change(source);
    assert.throws(() => plan(source));
  }
});

test("两个开发入口共用预检，宿主按同一工作区复算审批并在切换前执行目标镜像只读检查", () => {
  const read = path => readFileSync(path, "utf8");
  for (const path of ["scripts/devStack.ps1", "start.bat"]) {
    assert.match(read(path), /-Ptakeone-dev spring-boot:run/);
  }
  assert.match(read("apps/server/pom.xml"), /<id>takeone-dev<\/id>[\s\S]*<takeone.local>true<\/takeone.local>/);
  assert.match(read("Jenkinsfile"), /migrationPlan\.sh .*currentMigrationsHash "\$RELEASE_WORKSPACE"/);
  assert.match(read("deploy/compose.yaml"), /command: \["--takeone-release=\$\{TOONFLOW_RELEASE/);
  const deploy = read("deploy/deploy.sh");
  assert.match(deploy, /migrationPlan\.sh" .*currentMigrationsHash" "\$WORKSPACE"/);
  assert.match(deploy, /run --rm --no-deps -T server --check-release-data[\s\S]+\n        backup_database[\s\S]+write_atomic "\$APP_ROOT\/currentMigrationsHash"/);
});
