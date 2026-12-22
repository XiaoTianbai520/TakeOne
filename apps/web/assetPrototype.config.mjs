// 可丢弃的本机预览。复用应用入口、路由及 Vue 组件，所有 API 在本端口截断。
import base from "./vite.config.ts";

const demo = { id: 1, name: "潮汐盛夏", directory: "/demo/summer", path: "summer", role: "owner", ownerUserId: 1, memberCount: 1 };
const canvas = JSON.stringify({ toonflowCanvas: true, version: 1, viewport: { x: 110, y: 100, zoom: .84 }, nodes: [], edges: [] });
const files = new Map([["第三集.json", Buffer.from(canvas)], ["剧本.md", Buffer.from("# 第三集 · 海风\n\n午后的教室，风吹起窗帘。林小满回过头。")]]);
const mock = {
  name: "takeone-asset-prototype",
  configureServer(server) {
    server.middlewares.use("/api", async (req, res) => {
      const { pathname, searchParams } = new URL(req.url, "http://localhost");
      const file = searchParams.get("path") || "";
      res.setHeader("Cache-Control", "no-store");
      function ok(data) {
        res.setHeader("Content-Type", "application/json");
        res.end(JSON.stringify({ code: 200, data }));
      }
      switch (pathname) {
        case "/auth/me": return ok({ id: 1, username: "demo", nickname: "创作者", role: "user", helloCompleted: true });
        case "/auth/bootstrap": return ok({ hasUsers: true, allowRegistration: false });
        case "/settings/get": return ok({ ui: { theme: "dark", primaryColor: "#0a84ff", fontScale: 100, radius: 10 }, general: {} });
        case "/workspaces/projects": return ok([demo]);
        case "/workspaces/check": return ok({ ...demo, projectId: 1 });
        case "/workspaces/files/list": return ok({ directory: demo.directory, empty: !!file,
          entries: file ? [] : [...files.keys()].filter(key => !key.includes("/")).map(name => ({ name, path: name, type: "file" })) });
        case "/workspaces/files/stat": return ok({ exists: files.has(file), type: "file", revision: "demo" });
        case "/workspaces/files/read": {
          const bytes = files.get(file);
          if (!bytes) return res.writeHead(404).end();
          if (searchParams.get("snapshot") === "true") return ok({ text: bytes.toString(), encoding: "utf-8", revision: "demo" });
          res.setHeader("X-Toonflow-Revision", "demo");
          res.setHeader("Content-Type", "application/octet-stream");
          return res.end(bytes);
        }
        case "/workspaces/files/write": {
          if (req.method !== "PUT") return res.writeHead(405).end();
          const chunks = [];
          let size = 0;
          for await (const chunk of req) {
            if ((size += chunk.length) > 104857600) return res.writeHead(413).end();
            chunks.push(chunk);
          }
          // 画布以外的项目媒体只供当前演示进程回读。
          if (file.startsWith("assets/")) {
            const used = [...files.values()].reduce((sum, bytes) => sum + bytes.length, 0);
            if (used + size > 256 * 1024 * 1024) return res.writeHead(413).end();
            files.set(file, Buffer.concat(chunks));
          }
          return ok({ revision: "demo" });
        }
        case "/workspaces/files/mkdir": return ok({});
        default: return ok([]);
      }
    });
  },
};
export default env => {
  const config = base(env);
  return { ...config, cacheDir: "node_modules/.vite-asset-prototype",
    optimizeDeps: { ...config.optimizeDeps, entries: ["index.html"] },
    define: { ...config.define, "import.meta.env.assetPrototype": "true" },
    server: { host: "127.0.0.1", port: 5174, strictPort: true, cors: false },
    plugins: [mock, ...config.plugins] };
};
