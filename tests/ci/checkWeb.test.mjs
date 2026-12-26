import test from "node:test";
import assert from "node:assert/strict";
import { checkWebSource, runWebChecks } from "../../scripts/checkWeb.mjs";

test("仅有 React 正式入口和构建目标", () => {
  assert.deepEqual(runWebChecks(), []);
});

test("检查 TSX 可见旧品牌与素材库名称，允许技术标识和注释", () => {
  const check = source => checkWebSource(source, "apps/web/src/library/card.tsx");
  assert.deepEqual(check('// 档案\n<div className="toonflowCanvas" data-pkg="@toonflow/web">TakeOne · 我保存的</div>'), []);
  for (const label of ["待整理", "档案", "精选", "收藏"]) {
    assert.match(check('<Button aria-label="' + label + '"/>').join(), /glossary/);
  }
  assert.match(check('<h1 className="toonflowCanvas">欢迎使用 Toonflow</h1>').join(), /brand/);
  assert.match(check('const label = "ToonFlow 工作台"').join(), /brand/);
  assert.match(check('const demo = import.meta.env.assetPrototype;').join(), /prototype/);
});

test("拒绝旧组件、依赖及临时工作区引用", () => {
  for (const source of ['import("vue")', 'import x from "pinia"', 'import "@vue-flow/core"', 'import "dockview-vue"', 'import "motion-v"', 'import "./old.vue"', 'import "@toonflow/react"']) {
    assert.match(checkWebSource(source, "apps/web/src/page.tsx").join(), /retired/);
  }
});

test("标准表单使用 HeroUI，原生文件选择器仍可隐藏", () => {
  for (const input of ['<select />', '<input type="checkbox" />', '<input type="number" />']) {
    assert.match(checkWebSource(input, "apps/web/src/canvas/editor.tsx").join(), /form/);
  }
  assert.deepEqual(checkWebSource('<input hidden type="file" />', "apps/web/src/file.tsx"), []);
});
