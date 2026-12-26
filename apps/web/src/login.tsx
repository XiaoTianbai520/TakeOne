import { Button, Checkbox, Input, Label, TextField } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { Eye, EyeOff } from "lucide-react";
import { useState, type FormEvent } from "react";
import { Brand } from "./brand";
import { errorText, request, setSession, type AuthUser } from "./session";

export function Login() {
  const [register, setRegister] = useState(false);
  const bootstrap = useQuery({
    queryKey: ["bootstrap"],
    queryFn: () => request<{ hasUsers: boolean; allowRegistration: boolean }>({ url: "/api/auth/bootstrap" }),
  });
  const canRegister = bootstrap.data && (!bootstrap.data.hasUsers || bootstrap.data.allowRegistration);
  const signingUp = !!canRegister && register;

  return <main className="grid min-h-screen place-items-center py-6">
    <div className="grid w-[360px] gap-4">
      <div className="grid justify-items-center gap-4">
        <Brand />
        <h1 className="text-2xl font-semibold">{signingUp ? "创建账号" : "登录工作台"}</h1>
        {signingUp && !bootstrap.data?.hasUsers && <p className="text-sm text-muted">首个账号将成为系统管理员。</p>}
      </div>
      <AccountForm key={String(signingUp)} register={signingUp} switchMode={canRegister ? () => setRegister(!signingUp) : undefined} />
      {bootstrap.data && !canRegister && <p className="text-sm text-muted">公开注册已关闭。如需账号，请联系系统管理员。</p>}
      {bootstrap.isError && <Button variant="ghost" onPress={() => void bootstrap.refetch()}>重新读取注册设置</Button>}
    </div>
  </main>;
}

function AccountForm({ register, switchMode }: { register: boolean; switchMode?: () => void }) {
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [visible, setVisible] = useState(false);
  const [hint, setHint] = useState(false);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending) return;
    const form = event.currentTarget;
    const fields = new FormData(form);
    const username = String(fields.get("username")).trim();
    const nickname = String(fields.get("nickname") ?? "").trim();
    const password = String(fields.get("password"));
    if (!username) return setError("请输入用户名");
    if (register) {
      if (!/^[a-zA-Z0-9_-]{3,32}$/.test(username)) return setError("用户名需为 3–32 位字母、数字、下划线或连字符");
      const length = Array.from(password).length;
      if (length < 8 || length > 72 || /[\uD800-\uDFFF]/u.test(password)) return setError("密码长度需为 8–72 个字符");
      if (password !== fields.get("confirm")) return setError("两次输入的密码不一致");
    }
    setPending(true);
    setError("");
    try {
      const user = await request<AuthUser>({
        url: register ? "/api/auth/register" : "/api/auth/login", method: "POST",
        data: { username, password, nickname: nickname || undefined, rememberMe: fields.has("rememberMe") },
      });
      setSession(user);
    } catch (reason) {
      setError(errorText(reason));
      if (!register) {
        const input = form.elements.namedItem("password") as HTMLInputElement;
        input.value = "";
        input.focus();
      }
    } finally {
      setPending(false);
    }
  }

  return <form className="grid gap-3" onSubmit={submit}>
    <TextField name="username" isRequired autoFocus>
      <Label>用户名</Label>
      <Input autoComplete="username" placeholder={register ? "3–32 位字母、数字、_ 或 -" : "请输入用户名"} className="h-11" />
    </TextField>
    {register && <TextField name="nickname">
      <Label>昵称（选填）</Label>
      <Input autoComplete="nickname" maxLength={32} placeholder="默认使用用户名" className="h-11" />
    </TextField>}
    <TextField name="password" isRequired type={visible ? "text" : "password"}>
      <Label>密码</Label>
      <div className="relative">
        <Input autoComplete={register ? "new-password" : "current-password"} placeholder={register ? "8–72 个字符" : "请输入密码"} className="h-11 w-full pr-11" />
        <Button type="button" variant="ghost" size="sm" isIconOnly className="absolute top-1.5 right-1.5"
          aria-label={visible ? "隐藏密码" : "显示密码"} onPress={() => setVisible(!visible)}>
          {visible ? <EyeOff size={16} /> : <Eye size={16} />}
        </Button>
      </div>
    </TextField>
    {register && <TextField name="confirm" isRequired type={visible ? "text" : "password"}>
      <Label>确认密码</Label>
      <Input autoComplete="new-password" placeholder="再次输入密码" className="h-11" />
    </TextField>}
    <div className="flex items-center justify-between">
      <Checkbox name="rememberMe">
        <Checkbox.Content>
          <Checkbox.Control><Checkbox.Indicator /></Checkbox.Control>
          <Label>记住我</Label>
        </Checkbox.Content>
      </Checkbox>
      {!register && <Button type="button" variant="ghost" size="sm" aria-expanded={hint} onPress={() => setHint(!hint)}>忘记密码？</Button>}
    </div>
    {hint && <p role="status" className="text-sm text-muted">请联系系统管理员重置密码。</p>}
    {error && <p role="alert" className="text-sm text-danger">{error}</p>}
    <Button type="submit" size="lg" fullWidth className="mt-2 h-11 rounded-xl" isDisabled={pending}>{pending ? "提交中…" : register ? "注册并登录" : "登录"}</Button>
    {switchMode && <Button type="button" variant="ghost" fullWidth isDisabled={pending} onPress={switchMode}>
      {register ? "返回登录" : "创建账号"}
    </Button>}
  </form>;
}
