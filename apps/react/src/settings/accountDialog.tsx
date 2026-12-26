import { Button, Input, Label, Modal, Radio, RadioGroup } from "@heroui/react";
import { useState, type FormEvent } from "react";
import { errorText, queryClient, refreshSession, request, useUser } from "../session";

export const roles = { user: "普通成员", admin: "系统管理员" };
export const states = { active: "已启用", disabled: "已停用" };
export type Account = {
  id: number;
  username: string;
  nickname: string;
  role: keyof typeof roles;
  status: keyof typeof states;
  ownedProjectCount: number;
  joinedProjectCount: number;
  lastLoginAt: string | null;
};
export const usersUrl = "/api/admin/users";

type Action = "create" | "manage" | "role" | "status" | "reset" | "delete";

function CreateFields() {
  return <>
    <label>用户名<Input autoFocus fullWidth required name="username" placeholder="3–32 位字母、数字、下划线或连字符"
      autoComplete="off" pattern="[a-zA-Z0-9_\-]{3,32}" /></label>
    <label>昵称（选填）<Input fullWidth name="nickname" placeholder="默认与用户名相同" maxLength={32} /></label>
    <RadioGroup aria-label="系统角色" orientation="horizontal" defaultValue="user" name="role">
      {Object.entries(roles).map(([id, name]) => <Radio key={id} value={id}>
        <Radio.Content><Radio.Control><Radio.Indicator /></Radio.Control><Label>{name}</Label></Radio.Content>
      </Radio>)}
    </RadioGroup>
  </>;
}

export function AccountDialog({ target, close }: { target: Account | "create"; close: (message?: string) => void }) {
  const user = useUser();
  const account = target === "create" ? null : target;
  const self = account?.id === user.id;
  const title = account ? "管理账号" : "创建账号";
  const [action, setAction] = useState<Action>(account ? "manage" : "create");
  const [confirmation, setConfirmation] = useState("");
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const nextRole = account?.role === "admin" ? "user" : "admin";
  const disable = account?.status === "active";
  const submitLabels = {
    create: "创建", role: "确认变更", status: disable ? "确认停用" : "确认启用", reset: "确认重置", delete: "永久删除",
  };

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending || action === "manage") return;
    const form = new FormData(event.currentTarget);
    const password = String(form.get("password") ?? "");
    setPending(true);
    setError("");
    try {
      if (action === "create" || action === "reset") {
        const length = Array.from(password).length;
        if (length < 8 || length > 72 || /[\uD800-\uDFFF]/u.test(password)) throw new Error("密码长度需为 8–72 个字符");
      }
      if (!account) {
        const created = await request<Account>({ method: "POST", url: usersUrl, data: Object.fromEntries(form) });
        close("已创建账号 " + created.username);
        return;
      }
      const url = usersUrl + "/" + account.id;
      if (action === "delete") {
        if (self || confirmation !== account.username) throw new Error("请核对目标用户名");
        await request({ method: "DELETE", url, data: { confirmUsername: confirmation } });
        close("已永久删除账号 " + account.username);
      } else {
        const data = action === "reset" ? { resetPassword: password } :
          action === "role" ? { role: nextRole } : { status: disable ? "disabled" : "active" };
        await request({ method: "PATCH", url, data });
        if (self) await refreshSession();
        close(account.username + (action === "reset" ? " 的密码已重置" : " 的账号信息已更新"));
      }
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
      void queryClient.invalidateQueries({ queryKey: ["adminUsers", user.id] });
    }
  }

  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && !pending && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label={title}>
        <Modal.Heading>{title}</Modal.Heading>
        <form className="mt-4 grid gap-4 text-sm" onSubmit={submit}>
          {account ? <>
            <div className="break-all">
              <p className="font-semibold">{account.nickname} @{account.username}{self && "（我）"}</p>
              <p className="text-muted">{roles[account.role]} · {states[account.status]} · 拥有 {account.ownedProjectCount} 个项目</p>
            </div>
            {action === "manage" && <div className="grid grid-cols-2 gap-2">
              <Button type="button" variant="secondary" isDisabled={self} onPress={() => setAction("role")}>设为{roles[nextRole]}</Button>
              <Button type="button" variant="secondary" onPress={() => setAction("reset")}>重置密码</Button>
              <Button type="button" variant="secondary" isDisabled={self} onPress={() => setAction("status")}>{disable ? "停用账号" : "启用账号"}</Button>
              <Button type="button" variant="danger-soft" isDisabled={self} onPress={() => setAction("delete")}>删除账号</Button>
            </div>}
            {action === "role" && <p>将此账号设为{roles[nextRole]}。系统管理员可管理所有账号、注册和合成环境。项目访问权仍由项目成员身份决定。</p>}
            {action === "status" && <p>{disable ? "停用后，所有登录会立即失效，个人数据与项目归属保留。" : "启用后，该账号可以重新登录。"}</p>}
            {action === "reset" && <p>重置后，该账号的所有登录会立即失效。</p>}
            {action === "delete" && <>
              <p>将永久删除此账号、个人数据及其拥有的 {account.ownedProjectCount} 个项目。所有成员都将失去这些项目的访问权。其他人拥有的项目仅移除此成员。此操作无法撤销。</p>
              <label>确认用户名<Input fullWidth required autoComplete="off" placeholder={account.username}
                value={confirmation} onChange={event => setConfirmation(event.target.value)} /></label>
            </>}
          </> : <CreateFields />}
          {(action === "create" || action === "reset") && <label>{account ? "新密码" : "初始密码"}
            <Input fullWidth required name="password" type="password" autoComplete="new-password" placeholder="8–72 个字符" />
          </label>}
          {error && <p role="alert" className="text-danger">{error}</p>}
          <Modal.Footer>
            <Button type="button" variant="ghost" isDisabled={pending} onPress={() => close()}>取消</Button>
            {action !== "manage" && <Button type="submit" variant={action === "delete" ? "danger" : "primary"}
              isDisabled={pending || (action === "delete" && confirmation !== account?.username)}>
              {submitLabels[action]}
            </Button>}
          </Modal.Footer>
        </form>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
