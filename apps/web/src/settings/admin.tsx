import { Button, Input, Label, ListBox, Select, Switch, Table, Tabs } from "@heroui/react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { Puzzle, Shield } from "lucide-react";
import { lazy, useState } from "react";
import { errorText, queryClient, request, useUser } from "../session";
import type { SettingsSection } from "./types";
import { CompositionEnvironment } from "./compositionEnvironment";
import { AccountDialog, roles, states, usersUrl, type Account } from "./accountDialog";

type Registration = { allowRegistration: boolean };
type Accounts = { items: Account[]; total: number };
const settingsUrl = "/api/admin/settings";

function RegistrationControl() {
  const user = useUser();
  const queryKey = ["registration", user.id];
  const settings = useQuery({
    queryKey, gcTime: 0,
    queryFn: ({ signal }) => request<Registration>({ url: settingsUrl, signal }),
  });
  const change = useMutation({
    mutationFn: (allowRegistration: boolean) =>
      request<Registration>({ method: "PUT", url: settingsUrl, data: { allowRegistration } }),
    onSettled: () => queryClient.invalidateQueries({ queryKey }),
  });
  if (settings.isPending) return <p role="status">正在读取注册设置…</p>;
  if (settings.isError) return <p role="alert">{errorText(settings.error)} <Button onPress={() => void settings.refetch()}>重试</Button></p>;
  return <div>
    <Switch isSelected={settings.data.allowRegistration} isDisabled={change.isPending} onChange={value => change.mutate(value)}>
      <Switch.Content className="w-full justify-between">
        <Label>允许新用户公开注册</Label>
        <Switch.Control><Switch.Thumb /></Switch.Control>
      </Switch.Content>
    </Switch>
    <p className="text-muted">关闭后，仅系统管理员可以创建账号。</p>
    {change.isError && <p role="alert" className="text-danger">{errorText(change.error)}</p>}
  </div>;
}

function Filter({ label, options, value, update }: {
  label: string; options: Record<string, string>; value: string; update: (value: string) => void;
}) {
  return <Select aria-label={label} value={value || "all"} onChange={key => update(key === "all" ? "" : String(key))}>
    <Select.Trigger className="w-32"><Select.Value /><Select.Indicator /></Select.Trigger>
    <Select.Popover>
      <ListBox>{Object.entries({ all: "全部" + label, ...options }).map(([id, name]) =>
        <ListBox.Item key={id} id={id} textValue={name}>{name}</ListBox.Item>)}</ListBox>
    </Select.Popover>
  </Select>;
}

function AccountsPanel() {
  const user = useUser();
  const [filters, setFilters] = useState({ page: 1, pageSize: 10, role: "", status: "", query: "" });
  const [selected, select] = useState<Account | "create">();
  const [message, setMessage] = useState("");
  const accounts = useQuery({
    queryKey: ["adminUsers", user.id, filters], gcTime: 0,
    queryFn: ({ signal }) => request<Accounts>({ url: usersUrl, params: filters, signal }),
  });
  return <div className="grid gap-5 text-sm">
    <RegistrationControl />
    <form className="flex gap-2 border-t border-border pt-5" onSubmit={event => {
      event.preventDefault();
      const query = String(new FormData(event.currentTarget).get("query")).trim();
      setFilters({ ...filters, query, page: 1 });
    }}>
      <Input className="min-w-0 flex-1" aria-label="搜索账号" name="query" placeholder="用户名或昵称" maxLength={64} />
      <Filter label="角色" options={roles} value={filters.role} update={role => setFilters({ ...filters, role, page: 1 })} />
      <Filter label="状态" options={states} value={filters.status} update={status => setFilters({ ...filters, status, page: 1 })} />
      <Button variant="secondary" type="submit">搜索</Button>
      <Button type="button" onPress={() => select("create")}>创建账号</Button>
    </form>
    {message && <p role="status" className="break-all">{message}</p>}
    {accounts.isPending && <p role="status">正在读取账号…</p>}
    {accounts.isError && <p role="alert">{errorText(accounts.error)} <Button onPress={() => void accounts.refetch()}>重试</Button></p>}
    {accounts.isSuccess && <>
      <Table>
        <Table.ScrollContainer>
          <Table.Content aria-label="系统账号">
            <Table.Header>
              <Table.Column isRowHeader>账号</Table.Column>
              <Table.Column>系统角色</Table.Column>
              <Table.Column>状态</Table.Column>
              <Table.Column>项目</Table.Column>
              <Table.Column>最近登录</Table.Column>
              <Table.Column>操作</Table.Column>
            </Table.Header>
            <Table.Body renderEmptyState={() => "没有匹配的账号"}>
              {accounts.data.items.map(item => <Table.Row key={item.id} id={item.id}>
                <Table.Cell>
                  <p className="max-w-40 truncate font-medium" title={item.nickname}>{item.nickname}</p>
                  <p className="max-w-40 truncate text-xs text-muted" title={item.username}>@{item.username}</p>
                </Table.Cell>
                <Table.Cell>{roles[item.role]}</Table.Cell>
                <Table.Cell>{states[item.status]}</Table.Cell>
                <Table.Cell>拥有 {item.ownedProjectCount} · 加入 {item.joinedProjectCount}</Table.Cell>
                <Table.Cell>{item.lastLoginAt ? <time dateTime={item.lastLoginAt} title={new Date(item.lastLoginAt).toLocaleString("zh-CN")}>
                  {new Date(item.lastLoginAt).toLocaleDateString("zh-CN")}
                </time> : "从未登录"}</Table.Cell>
                <Table.Cell><Button size="sm" variant="secondary" onPress={() => select(item)}>管理</Button></Table.Cell>
              </Table.Row>)}
            </Table.Body>
          </Table.Content>
        </Table.ScrollContainer>
      </Table>
      <div className="flex items-center gap-2">
        <span className="mr-auto">共 {accounts.data.total} 个账号 · 第 {filters.page} 页</span>
        <Button size="sm" variant="ghost" isDisabled={filters.page === 1}
          onPress={() => setFilters({ ...filters, page: filters.page - 1 })}>上一页</Button>
        <Button size="sm" variant="ghost" isDisabled={filters.page * filters.pageSize >= accounts.data.total}
          onPress={() => setFilters({ ...filters, page: filters.page + 1 })}>下一页</Button>
      </div>
    </>}
    {selected && <AccountDialog target={selected} close={result => {
      select(undefined);
      setMessage(result ?? "");
    }} />}
  </div>;
}

function Admin() {
  return <Tabs>
    <Tabs.ListContainer>
      <Tabs.List aria-label="系统管理">
        <Tabs.Tab id="accounts">账号与注册<Tabs.Indicator /></Tabs.Tab>
        <Tabs.Tab id="environment">合成环境<Tabs.Indicator /></Tabs.Tab>
      </Tabs.List>
    </Tabs.ListContainer>
    <Tabs.Panel id="accounts" className="pt-5"><AccountsPanel /></Tabs.Panel>
    <Tabs.Panel id="environment" className="pt-5"><CompositionEnvironment /></Tabs.Panel>
  </Tabs>;
}

export const adminSections: SettingsSection[] = [
  { id: "admin", label: "系统管理", icon: Shield, component: Admin },
  { id: "skills", label: "技能管理", icon: Puzzle, component: lazy(() => import("./skills")) },
];
