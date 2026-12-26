import { Button, Input, Label, Modal, Radio, RadioGroup, TextField } from "@heroui/react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { useEffect, useRef, useState } from "react";
import { projectsUrl, roleNames, type Project } from "./projects";
import { errorText, queryClient, request, useUser } from "./session";

type Member = { userId: number; username: string; nickname: string; role: Project["role"] };
type Role = "editor" | "manager";
type Confirmation = { type: "remove" | "transfer"; member: Member };
type Change =
  | { type: "invite"; username: string; role: Role }
  | { type: "role"; userId: number; role: Role }
  | Confirmation;

export function ProjectMembers({ project, close }: { project: Project; close: () => void }) {
  const user = useUser();
  const membersUrl = projectsUrl + "/" + project.id + "/members";
  const key = ["projectMembers", user.id, project.id];
  const members = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => request<Member[]>({ url: membersUrl, signal }),
    refetchInterval: 5000,
    gcTime: 0,
  });
  const inviteInput = useRef<HTMLInputElement>(null);
  const [username, setUsername] = useState("");
  const [inviteRole, setInviteRole] = useState<Role>("editor");
  const [confirmation, confirm] = useState<Confirmation>();
  const me = members.data?.find(member => member.userId === user.id);
  const owner = me?.role === "owner";
  const manager = me?.role === "manager";
  useEffect(() => {
    if (!confirmation) return;
    const target = members.data?.find(item => item.userId === confirmation.member.userId);
    if (!members.isSuccess || target?.role !== confirmation.member.role ||
        (confirmation.type === "transfer" && !owner) ||
        (target.userId !== user.id && !owner && !manager)) confirm(undefined);
  }, [confirmation, members.data, members.isSuccess, manager, owner, user.id]);
  const transferring = confirmation?.type === "transfer";
  const leaving = confirmation?.member.userId === user.id;
  const title = transferring ? "转让所有权" : leaving ? "退出项目" : "移除成员";
  const change = useMutation({
    mutationFn: (action: Change) => {
      switch (action.type) {
        case "invite": return request({ method: "POST", url: membersUrl, data: { username: action.username, role: action.role } });
        case "role": return request({ method: "PATCH", url: membersUrl + "/" + action.userId, data: { role: action.role } });
        case "remove": return request({ method: "DELETE", url: membersUrl + "/" + action.member.userId });
        case "transfer": return request({
          method: "POST", url: projectsUrl + "/" + project.id + "/transfer", data: { targetUserId: action.member.userId },
        });
      }
    },
    onSettled: async () => {
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: key }),
        queryClient.invalidateQueries({ queryKey: ["projects", user.id] }),
      ]);
    },
    onSuccess: (_, action) => {
      if (action.type === "invite") setUsername("");
      confirm(undefined);
    },
  });
  const busy = change.isPending;

  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center" size="lg">
      <Modal.Dialog aria-label="项目成员" className="w-[min(720px,90vw)] max-w-none">
        <Modal.CloseTrigger aria-label="关闭项目成员" />
        <Modal.Heading className="truncate pr-10">项目成员 · {project.name}</Modal.Heading>
        {members.isPending && <p role="status">正在读取成员…</p>}
        {members.isError && <p role="alert">{errorText(members.error)} <Button onPress={() => void members.refetch()}>重试</Button></p>}
        {members.isSuccess && <>
          {(owner || manager) && <form className="my-4 flex items-end gap-4" onSubmit={event => {
            event.preventDefault();
            inviteInput.current?.focus();
            if (!busy) change.mutate({ type: "invite", username: username.trim(), role: owner ? inviteRole : "editor" });
          }}>
            <TextField className="flex-1" isRequired value={username} onChange={setUsername} isReadOnly={busy}>
              <Label>用户名</Label><Input ref={inviteInput} placeholder="输入已有账号的用户名" maxLength={32} />
            </TextField>
            {owner ? <RadioGroup aria-label="邀请角色" orientation="horizontal" value={inviteRole} isDisabled={busy}
              onChange={role => setInviteRole(role === "manager" ? role : "editor")} className="mb-2 gap-3">
              {(["editor", "manager"] as const).map(role => <Radio key={role} value={role}>
                <Radio.Content><Radio.Control><Radio.Indicator /></Radio.Control><Label>{roleNames[role]}</Label></Radio.Content>
              </Radio>)}
            </RadioGroup> : <span className="mb-2 text-sm text-muted">仅可邀请编辑者</span>}
            <Button type="submit" isDisabled={busy || !username.trim()}>邀请成员</Button>
          </form>}
          <ul aria-label="成员列表" className="max-h-[50vh] divide-y divide-border overflow-auto">
            {members.data.map(member => {
              const { userId, username, nickname, role } = member;
              const next = role === "editor" ? "manager" : "editor";
              const label = next === "manager" ? "设为管理员" : "设为编辑者";
              const canRemove = userId !== user.id && role !== "owner" && (owner || (manager && role === "editor"));
              return <li key={userId} className="flex items-center gap-2 py-3 text-sm">
                <div className="mr-auto min-w-0">
                  <p className="truncate font-medium">{nickname}{userId === user.id && "（我）"}</p>
                  <p className="truncate text-xs text-muted">@{username}</p>
                </div>
                <span className="text-muted">{roleNames[role]}</span>
                {owner && role !== "owner" && <Button size="sm" variant="ghost" isDisabled={busy}
                  aria-label={label + " " + username}
                  onPress={() => change.mutate({ type: "role", userId, role: next })}>{label}</Button>}
                {owner && role !== "owner" && <Button size="sm" variant="ghost" isDisabled={busy}
                  aria-label={"转让所有权 " + username} onPress={() => confirm({ type: "transfer", member })}>转让所有权</Button>}
                {userId === user.id && !owner && <Button size="sm" variant="danger-soft" isDisabled={busy}
                  onPress={() => confirm({ type: "remove", member })}>退出项目</Button>}
                {canRemove && <Button size="sm" variant="danger-soft" aria-label={"移除 " + username}
                  isDisabled={busy} onPress={() => confirm({ type: "remove", member })}>移除</Button>}
              </li>;
            })}
          </ul>
        </>}
        {change.isError && !confirmation && <p role="alert" className="text-danger">{errorText(change.error)}</p>}
        {confirmation && <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && !busy && confirm(undefined)}>
          <Modal.Container placement="center">
            <Modal.Dialog aria-label={title}>
              <Modal.Heading>{title}</Modal.Heading>
              <p className="my-4 break-all text-sm">
                {transferring ? <>「{project.name}」将转让给 @{confirmation.member.username}。你将成为项目管理员，无法再删除或转让项目。</> :
                  leaving ? <>退出后，你将无法访问项目「{project.name}」，需要重新邀请才能加入。</> :
                    <>移除 @{confirmation.member.username} 后，对方将无法访问项目「{project.name}」。</>}
              </p>
              {change.isError && <p role="alert" className="text-danger">{errorText(change.error)}</p>}
              <Modal.Footer>
                <Button variant="ghost" isDisabled={busy} onPress={() => confirm(undefined)}>取消</Button>
                <Button variant="danger" isDisabled={busy}
                  onPress={() => change.mutate(confirmation)}>
                  {transferring ? "确认转让" : leaving ? "确认退出" : "确认移除"}
                </Button>
              </Modal.Footer>
            </Modal.Dialog>
          </Modal.Container>
        </Modal.Backdrop>}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
