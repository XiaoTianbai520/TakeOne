import { Button, Dropdown, Input, Label, Modal, TextField } from "@heroui/react";
import { Check, ChevronDown, Plus } from "lucide-react";
import logo from "@toonflow/assets/logo.svg";
import { useState } from "react";
import { ManagerToggle } from "./manager";
import { useCanvas } from "./editor";
import { roleNames, useProjects, workspacePath, type Project } from "../projects";

type NavigationProps = {
  project: Project;
  paths: string[];
  active?: string;
  leave: (url: string) => void;
  open: (path: string, create?: boolean) => Promise<boolean>;
  refresh: () => void;
  busy: boolean;
  error: string;
};

export function CanvasNavigation({ project, paths, active, leave, open, refresh, busy, error }: NavigationProps) {
  const { data: projects } = useProjects();
  const [creating, setCreating] = useState(false);
  const [name, setName] = useState("");
  return <nav aria-label="工作台导航" className="ws-tl">
    <Button className="ws-brand" variant="ghost" isIconOnly aria-label="返回首页" isDisabled={busy} onPress={() => leave("/home")}><img alt="" src={logo} /></Button>
    <Dropdown>
      <Button variant="ghost" aria-label="切换项目" isDisabled={busy}>
        <span className="max-w-44 truncate" title={roleNames[project.role] + " · " + project.memberCount + " 名成员"}>{project.name}</span>
        <ChevronDown size={14} />
      </Button>
      <Dropdown.Popover placement="bottom start" className="max-h-[70vh] w-64 overflow-y-auto">
        <Dropdown.Menu aria-label="我的项目">
          {projects?.map(item => <Dropdown.Item id={item.id} key={item.id} textValue={item.name}
            onAction={() => { if (project.id !== item.id) leave(workspacePath(item.id)); }}>
            <span className="flex-1 truncate">{item.name}</span>{project.id === item.id && <Check size={15} />}
          </Dropdown.Item>)}
        </Dropdown.Menu>
      </Dropdown.Popover>
    </Dropdown>
    <span className="ws-sep" />
    <Dropdown onOpenChange={visible => { if (visible) refresh(); }}>
      <Button variant="ghost" aria-label="切换画布" isDisabled={busy}>
        <span className="max-w-52 truncate">{active?.slice(0, -5) ?? "选择画布"}</span><ChevronDown size={14} />
      </Button>
      <Dropdown.Popover placement="bottom start" className="max-h-[70vh] w-64 overflow-y-auto">
        <Dropdown.Menu aria-label="项目画布">
          <Dropdown.Item id="new" textValue="新建画布" onAction={() => {
            setName("");
            setCreating(true);
          }}><Plus size={16} />新建画布</Dropdown.Item>
          {paths.map(path => <Dropdown.Item key={path} id={path} textValue={path.slice(0, -5)}
            onAction={() => { if (path !== active) void open(path); }}>
            <span className="flex-1 truncate" title={path}>{path.slice(0, -5)}</span>{active === path && <Check size={15} />}
          </Dropdown.Item>)}
        </Dropdown.Menu>
      </Dropdown.Popover>
    </Dropdown>
    {active && <><span className="ws-sep" /><ManagerToggle /></>}
    {creating && <Modal.Backdrop isOpen onOpenChange={visible => { if (!visible && !busy) setCreating(false); }} variant="opaque">
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="新建画布">
          <Modal.Heading>新建画布</Modal.Heading>
          <form className="mt-4 grid gap-4" onSubmit={async event => {
            event.preventDefault();
            if (await open(name.trim() + ".json", true)) setCreating(false);
          }}>
            <TextField autoFocus isRequired value={name} onChange={setName} validate={value =>
              !value.trim() || /^[.]/.test(value.trim()) || /[<>:"/\\|?*]/.test(value) ? "请输入有效的画布名称" : null}>
              <Label>画布名称</Label><Input placeholder="例如，第二集分镜" />
            </TextField>
            {error && <p role="alert" className="text-danger">{error}</p>}
            {active && <SaveError />}
            <Modal.Footer>
              <Button variant="ghost" type="button" isDisabled={busy} onPress={() => setCreating(false)}>取消</Button>
              <Button type="submit" isDisabled={busy}>创建画布</Button>
            </Modal.Footer>
          </form>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </nav>;
}

function SaveError() {
  const error = useCanvas(state => state.error);
  return error && <p role="alert" className="text-danger">{error} 请取消后处理保存问题。</p>;
}
