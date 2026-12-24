import test from "node:test";
import assert from "node:assert/strict";
import {
  checkAssetGlossaryContent,
  checkLegacyPrototypeRefContent,
  checkMotionCenterTransformContent,
  checkOldBrandContent,
  checkVueBlockOrderContent,
  extractBareImports,
  extractElementComponents,
  runWebChecks,
} from "../../scripts/checkWeb.mjs";

test("检测 Vue SFC 顶层区块顺序（template → script → style）", () => {
  const valid = "<template><div /></template>\n<script setup lang=\"ts\"></script>\n<style scoped></style>\n";
  assert.deepEqual(checkVueBlockOrderContent(valid, "demo.vue"), []);

  const invalid = "<script setup lang=\"ts\"></script>\n<template><div /></template>\n<style scoped></style>\n";
  const errors = checkVueBlockOrderContent(invalid, "demo.vue");
  assert.equal(errors.length, 1);
  assert.match(errors[0], /vue-block-order/);
});

test("检测用户可见旧品牌文案同时放行技术标识符", () => {
  const valid = "<template><div class=\"toonflowCanvas\" data-pkg=\"@toonflow/web\">TakeOne</div></template>";
  assert.deepEqual(checkOldBrandContent(valid, "demo.vue"), []);

  const invalid = "<template><h1>欢迎使用 Toonflow</h1></template>";
  const errors = checkOldBrandContent(invalid, "demo.vue");
  assert.equal(errors.length, 1);
  assert.match(errors[0], /brand/);
});

test("提取裸导入与 Element Plus 组件并跳过 type-only 与本地路径", () => {
  const code = `
    import type { Ref } from "vue";
    import { Motion } from "motion-v";
    import { ElDialog, type FormInstance } from "element-plus";
    import localComp from "@/components/local.vue";
    import { read } from "@toonflow/file";
    import "x-sender/lib/XSender.css";
  `;
  assert.deepEqual(extractBareImports(code).sort(), ["element-plus", "motion-v"]);
  assert.deepEqual(extractElementComponents(`<template><el-drawer /><el-dialog /></template>\n<script>${code}</script>`).sort(), [
    "dialog",
    "drawer",
  ]);
});

test("检测素材库禁用旧术语并忽略代码注释", () => {
  const valid = "<template><!-- 档案 --><button>创作资产 · 待精选</button></template>\n<script setup lang=\"ts\">// 档案字段\nconst label = \"待精选\";</script>";
  assert.deepEqual(checkAssetGlossaryContent(valid, "apps/web/src/components/assetLibrary/demo.vue"), []);

  const invalid = "<template><button>新建档案</button></template>\n<script setup lang=\"ts\">const tip = \"待整理\";</script>";
  const errors = checkAssetGlossaryContent(invalid, "apps/web/src/components/assetLibrary/demo.vue");
  assert.equal(errors.length, 2);
  assert.match(errors[0], /glossary/);
  assert.match(errors[1], /glossary/);
});

test("检测残留 assetPrototype 引用与 Motion translateX(-50%) 冲突", () => {
  const protoRef = "const demo = import.meta.env.DEV && import.meta.env.assetPrototype;";
  assert.equal(checkLegacyPrototypeRefContent(protoRef, "demo.vue").length, 1);

  const motionBad = "<template><Motion class=\"pill\" :animate=\"{ y: 0 }\">ok</Motion></template><style>.pill { transform: translateX(-50%); }</style>";
  assert.equal(checkMotionCenterTransformContent(motionBad, "demo.vue").length, 1);

  const motionOk = "<template><div class=\"anchor\"><Motion class=\"pill\" :animate=\"{ y: 0 }\">ok</Motion></div></template><style>.anchor { transform: translateX(-50%); }</style>";
  assert.deepEqual(checkMotionCenterTransformContent(motionOk, "demo.vue"), []);
});

test("当前仓库 Web 源码应通过全部机械约束检查", () => {
  assert.deepEqual(runWebChecks(), []);
});
