import { fileURLToPath } from "node:url";
import { defineConfig, loadEnv } from "vite";
import vue from "@vitejs/plugin-vue";
import components from "unplugin-vue-components/vite";
import { ElementPlusResolver } from "unplugin-vue-components/resolvers";
import postcssConfig from "../../postcss.config.ts";

// 工作区、文档与画布等路由均为懒加载，首屏依赖扫描覆盖不到它们的第三方依赖；
// 运行期才发现新依赖会触发二次预构建并整页刷新，这里显式列入并提前打包。
const prebundleDeps = [
  "@aws-crypto/sha256-browser",
  "@dagrejs/dagre",
  "@earendil-works/pi-agent-core",
  "@earendil-works/pi-ai",
  "@form-create/element-ui",
  "@markmend/ast",
  "@tabler/icons-vue",
  "@tanstack/vue-virtual",
  "@tdesign-vue-next/chat",
  "@tdesign-vue-next/chat/es/chat-item",
  "@tdesign-vue-next/chat/es/chat-reasoning",
  "@tiptap/core",
  "@tiptap/extension-find-and-replace",
  "@tiptap/extension-highlight",
  "@tiptap/extension-image",
  "@tiptap/extension-list",
  "@tiptap/extension-subscript",
  "@tiptap/extension-superscript",
  "@tiptap/extension-table",
  "@tiptap/extension-text-align",
  "@tiptap/markdown",
  "@tiptap/pm/model",
  "@tiptap/pm/state",
  "@tiptap/pm/view",
  "@tiptap/starter-kit",
  "@tiptap/vue-3",
  "@vue-flow/background",
  "@vue-flow/core",
  "@vue-flow/minimap",
  "axios",
  "dockview-vue",
  "dompurify",
  "element-plus",
  "element-plus/es/locale/lang/zh-cn",
  "eventsource-parser/stream",
  "lodash-es",
  "marked",
  "pinia",
  "pinia-plugin-persistedstate",
  "shiki/bundle/web",
  "shiki/engine/javascript",
  "tdesign-vue-next",
  "tdesign-vue-next/es/locale/zh_CN",
  "uuid",
  "vue-draggable-plus",
  "vue-router",
  "vue-stream-markdown",
  "x-sender",
  "zod",
];

// unplugin-vue-components 按需注入的组件样式同样是运行期才出现的裸导入，需要一并提前预构建。
// v1.1 新增界面（/login、项目台成员管理、个人账号、用户与系统管理）用到的组件已全部登记在下方清单中；
// 新增 El* 组件时按 kebab-case 去掉 el- 前缀追加，避免首次进入该路由触发二次预构建刷新。
const elementStyleComponents = [
  "alert",
  "button",
  "card",
  "checkbox",
  "checkbox-group",
  "collapse",
  "collapse-item",
  "color-picker",
  "config-provider",
  "container",
  "dialog",
  "divider",
  "dropdown",
  "dropdown-item",
  "dropdown-menu",
  "empty",
  "form",
  "form-item",
  "header",
  "icon",
  "image",
  "image-viewer",
  "input",
  "input-number",
  "input-tag",
  "link",
  "loading",
  "main",
  "option",
  "option-group",
  "pagination",
  "popconfirm",
  "popover",
  "progress",
  "radio",
  "radio-button",
  "radio-group",
  "scrollbar",
  "segmented",
  "select",
  "slider",
  "space",
  "switch",
  "tab-pane",
  "table",
  "table-column",
  "table-v2",
  "tabs",
  "tag",
  "text",
  "tooltip",
  "tree",
];

export default defineConfig(({ mode }) => ({
  css: { postcss: postcssConfig },
  optimizeDeps: {
    include: [...prebundleDeps, ...elementStyleComponents.map((name) => `element-plus/es/components/${name}/style/css`)],
  },
  define: {
    "import.meta.env.appVersion": JSON.stringify(loadEnv(mode, ".", "").appVersion ?? "2.0.0"),
  },
  server: {
    proxy: {
      "/api": {
        target: "http://127.0.0.1:3000",
        changeOrigin: false,
        configure(proxy) {
          proxy.on("proxyReq", (request, incoming) => {
            request.setHeader("x-toonflow-local-client", ["127.0.0.1", "::1", "::ffff:127.0.0.1"].includes(incoming.socket.remoteAddress ?? "") ? "1" : "0");
          });
        },
      },
    },
  },
  resolve: {
    alias: [
      { find: "@", replacement: fileURLToPath(new URL("./src", import.meta.url)) },
      { find: /^shiki$/, replacement: fileURLToPath(new URL("./src/lib/shiki.ts", import.meta.url)) },
    ],
  },
  build: {
    outDir: "../../build/web",
    emptyOutDir: true,
  },
  plugins: [
    vue(),
    components({
      globsExclude: ["src/components/settings/panels/**/*Dialog.vue"],
      dts: "src/types/components.d.ts",
      resolvers: [
        ElementPlusResolver(),
        (name) => {
          if (name.startsWith("Icon")) return { name, from: "@tabler/icons-vue" };
        },
      ],
    }),
  ],
}));
