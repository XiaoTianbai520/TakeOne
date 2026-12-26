import { QueryClientProvider } from "@tanstack/react-query";
import { Button } from "@heroui/react";
import { createRoot } from "react-dom/client";
import { HashRouter, Navigate, useLocation } from "react-router-dom";
import { errorText, queryClient, useSession } from "./session";
import { Login } from "./login";
import { lazy, Suspense } from "react";
import { Hello } from "./hello";
import { AccountSettings } from "./settings/appearance";
import "./style.css";

const ProjectRoute = lazy(() => import("./projects").then(module => ({ default: module.ProjectRoute })));
const Home = lazy(() => import("./home").then(module => ({ default: module.Home })));

function App() {
  const { pathname, search } = useLocation();
  const session = useSession();
  if (session.isPending) return <p role="status">正在确认登录状态…</p>;
  if (session.isError) return <main role="alert">
    {errorText(session.error)} <Button onPress={() => void session.refetch()}>重试</Button>
  </main>;

  if (!session.data) {
    if (pathname === "/login") return <Login />;
    const redirect = ["/workspace", "/canvas"].includes(pathname) ? "?redirect=" + encodeURIComponent("/workspace" + search) : "";
    return <Navigate to={"/login" + redirect} replace />;
  }

  if (!session.data.helloCompleted) return pathname === "/hello" ? <AccountSettings key={session.data.id}><Hello /></AccountSettings> : <Navigate to="/hello" replace />;
  if (pathname === "/login") {
    const target = new URLSearchParams(search).get("redirect");
    return <Navigate to={target && /^\/workspace(?:\?|$)/.test(target) ? target : "/home"} replace />;
  }
  if (pathname === "/canvas") return <Navigate to={"/workspace" + search} replace />;
  if (pathname === "/workspace" || pathname === "/home") return <AccountSettings key={session.data.id}>{pathname === "/workspace" ? <ProjectRoute /> : <Home />}</AccountSettings>;
  return <Navigate to="/home" replace />;
}

createRoot(document.getElementById("root")!).render(
  <QueryClientProvider client={queryClient}>
    <HashRouter>
      <Suspense fallback={<p role="status">正在加载…</p>}><App /></Suspense>
    </HashRouter>
  </QueryClientProvider>,
);
