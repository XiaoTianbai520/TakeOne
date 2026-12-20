import test from "node:test";
import assert from "node:assert/strict";
import {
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

test("当前仓库 Web 源码应通过全部机械约束检查", () => {
  assert.deepEqual(runWebChecks(), []);
});
