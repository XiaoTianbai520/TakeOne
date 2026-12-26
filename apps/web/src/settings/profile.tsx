import { Button, Input, Label, Switch } from "@heroui/react";
import { useState, type FormEvent } from "react";
import { LogoutButton } from "../logout";
import { errorText, refreshSession, request, useUser } from "../session";
import { saveSettings, useSettings } from "./store";

export function Profile() {
  const user = useUser();
  const [pending, setPending] = useState(false);
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    setPending(true);
    setStatus("");
    setError("");
    try {
      if (data.has("nickname")) {
        const nickname = String(data.get("nickname")).trim();
        if (!nickname) throw new Error("请输入昵称");
        await request({ method: "PATCH", url: "/api/auth/profile", data: { nickname } });
        await refreshSession();
        setStatus("个人资料已保存");
      } else {
        const oldPassword = String(data.get("oldPassword"));
        const newPassword = String(data.get("newPassword"));
        const length = Array.from(newPassword).length;
        if (length < 8 || length > 72 || /[\uD800-\uDFFF]/u.test(newPassword)) throw new Error("新密码长度需为 8–72 个字符");
        if (oldPassword === newPassword) throw new Error("新密码不能与当前密码相同");
        if (newPassword !== data.get("confirm")) throw new Error("两次输入的新密码不一致");
        await request({ method: "PUT", url: "/api/auth/password", data: { oldPassword, newPassword } });
        form.reset();
        setStatus("密码已修改，其他设备上的登录已失效");
      }
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  return <div className="grid gap-5 text-sm">
    <div className="flex items-center justify-between">
      <p>{user.username} · {user.role === "admin" ? "系统管理员" : "普通成员"} · {new Date(user.createdAt).toLocaleDateString("zh-CN")} 加入</p>
      <LogoutButton />
    </div>
    <form className="flex items-end gap-3" onSubmit={save}>
      <label className="flex-1">昵称<Input fullWidth name="nickname" defaultValue={user.nickname} required maxLength={32} autoComplete="nickname" /></label>
      <Button type="submit" isDisabled={pending}>保存资料</Button>
    </form>
    <form className="grid grid-cols-2 gap-4 border-t border-border pt-5" onSubmit={save}>
      <label className="col-span-2">当前密码<Input fullWidth name="oldPassword" type="password" required autoComplete="current-password" /></label>
      <label>新密码<Input fullWidth name="newPassword" type="password" required placeholder="8–72 个字符" autoComplete="new-password" /></label>
      <label>确认新密码<Input fullWidth name="confirm" type="password" required autoComplete="new-password" /></label>
      <Button className="justify-self-start" type="submit" isDisabled={pending} variant="secondary">修改密码</Button>
    </form>
    {error && <p role="alert" className="text-danger">{error}</p>}
    {status && <p role="status">{status}</p>}
  </div>;
}

export function Preferences() {
  const { general } = useSettings();
  const [error, setError] = useState("");
  async function toggle(enabled: boolean) {
    setError("");
    try {
      await saveSettings(current => ({ general: { ...current.general, canvasEdgeColorMode: enabled ? "theme" : "none" } }));
    } catch (reason) {
      setError(errorText(reason));
    }
  }
  return <div className="grid gap-2">
    <Switch isSelected={general?.canvasEdgeColorMode !== "none"} onChange={enabled => void toggle(enabled)}>
      <Switch.Content className="w-full justify-between">
        <Label>高亮直接连线</Label>
        <Switch.Control><Switch.Thumb /></Switch.Control>
      </Switch.Content>
    </Switch>
    <p className="text-sm text-muted">在画布上选中或拖动节点时，突出与它直接相连的线条。</p>
    {error && <p role="alert" className="text-danger">{error}</p>}
  </div>;
}
