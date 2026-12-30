import { Button, Label, Switch, TextArea } from "@heroui/react";
import { ArrowLeft, ChevronRight, FileJson, Pencil, Plus } from "lucide-react";
import { useContext, useState } from "react";
import { Catalog, mediaPresets, mediaTypes, previewTemplate, textPreset, type Provider } from "./modelCatalog";
import { Brand, ModelForm } from "./modelForm";

function MediaPicker({
  installed,
  choose,
  source,
  setSource,
}: {
  installed: Provider[];
  choose: (p: Provider) => void;
  source: string;
  setSource: (s: string) => void;
}) {
  const [issue, setIssue] = useState("");
  function preview() {
    try {
      const item = previewTemplate(source);
      if (installed.some((p) => p.id === item.id)) throw Error("此供应商已添加，请返回列表编辑。");
      choose(item);
    } catch (error) {
      setIssue(error instanceof Error ? error.message : "请检查模板。");
    }
  }
  return (
    <div>
      {mediaPresets.map((p) => {
        const exists = installed.some((item) => item.id === p.id);
        return (
          <Button key={p.id} variant="ghost" className="mc-pick" aria-label={p.label} isDisabled={exists} onPress={() => choose(p)}>
            <Brand name={p.label} />
            <span>
              {p.label}
              <small>{mediaTypes(p)}生成</small>
            </span>
            <small>{p.models.length} 个模型</small>
            {exists ? "已添加" : <ChevronRight size={18} />}
          </Button>
        );
      })}
      <details className="mc-detail mc-import" open={Boolean(source) || undefined}>
        <summary>
          <FileJson size={17} />
          导入自定义模板
          <ChevronRight size={16} />
        </summary>
        <p>只预览模型清单。请粘贴不含密钥的声明式 JSON，最大 2 MB。</p>
        <TextArea
          aria-label="供应商模板"
          value={source}
          onChange={(e) => {
            setSource(e.target.value);
            setIssue("");
          }}
        />
        {issue && (
          <p role="alert" className="mc-danger">
            {issue}
          </p>
        )}
        <Button size="sm" onPress={preview}>
          校验模板
        </Button>
      </details>
    </div>
  );
}

function Providers({ kind }: { kind: "text" | "media" }) {
  const catalog = useContext(Catalog)!;
  const list = catalog[kind];
  const [editing, setEditing] = useState<Provider>();
  const [adding, setAdding] = useState(false);
  const [notice, setNotice] = useState("");
  const [source, setSource] = useState("");
  const text = kind === "text";
  function reset() {
    setEditing(undefined);
    setAdding(false);
    setNotice("");
    setSource("");
  }
  function commit(items: Provider[], message: string) {
    catalog.save(kind, items);
    reset();
    setNotice(message);
  }
  if (editing || adding)
    return (
      <div className="mc mc-editor">
        <div className="mc-heading">
          <Button
            variant="ghost"
            isIconOnly
            size="sm"
            aria-label="返回供应商列表"
            onPress={() => {
              if (adding && editing && !text) setEditing(undefined);
              else reset();
            }}>
            <ArrowLeft size={17} />
          </Button>
          {editing && <Brand name={editing.label} />}
          <h3 title={editing?.label}>{editing && (!adding || !text) ? editing.label : "添加供应商"}</h3>
          {!text && editing && <span>{mediaTypes(editing)}生成</span>}
          {editing?.supportsBalance && (
            <Button size="sm" variant="ghost" onPress={() => setNotice("离线演示，无法查询余额。")}>
              查询余额
            </Button>
          )}
        </div>
        {notice && <p role="status">{notice}</p>}
        {editing ? (
          <ModelForm
            initial={editing}
            adding={adding}
            others={list.filter((p) => p !== editing)}
            onCancel={reset}
            onSave={(value) => commit(adding ? [...list, value] : list.map((p) => (p === editing ? value : p)), "已保存到本次预览")}
            onRemove={
              adding
                ? undefined
                : () =>
                    commit(
                      list.filter((p) => p !== editing),
                      "已从本次预览移除",
                    )
            }
          />
        ) : (
          <MediaPicker installed={list} choose={setEditing} source={source} setSource={setSource} />
        )}
      </div>
    );

  return (
    <div className="mc">
      <div className="mc-intro">
        <p>{text ? "助手用这些模型对话、写剧本和拆分镜头。" : "为画布接入图片、视频和音频生成模型。"}</p>
        <Button
          className="mc-primary"
          onPress={() => {
            setNotice("");
            setAdding(true);
            if (text) setEditing(textPreset(list.some((p) => p.id === textPreset().id)));
          }}>
          <Plus size={16} />
          添加供应商
        </Button>
      </div>
      {!list.length && <p className="mc-empty">尚未添加供应商</p>}
      {list.map((item) => (
        <div className="mc-row" key={item.id}>
          <Button
            className="mc-open"
            variant="ghost"
            aria-label={(text ? "编辑 " : "配置 ") + item.label}
            onPress={() => {
              setNotice("");
              setEditing(item);
            }}>
            <Brand name={item.label} />
            <span>
                <strong title={item.label}>{item.label}</strong>
              <small>
                {text
                  ? item.models
                      .slice(0, 2)
                      .map((m) => m.label)
                      .join("  ·  ") + (item.models.length > 2 ? " 等 " + item.models.length + " 个模型" : "")
                  : mediaTypes(item) + "生成  ·  " + item.models.length + " 个模型"}
              </small>
            </span>
            {text ? <Pencil size={16} /> : <ChevronRight size={18} />}
          </Button>
          <Switch
            size="sm"
            className="mc-toggle"
            aria-label={"启用 " + item.label}
            isSelected={item.enabled}
            onChange={(enabled) =>
              commit(
                list.map((p) => (p === item ? { ...p, enabled } : p)),
                item.label + (enabled ? " 已启用" : " 已停用"),
              )
            }>
            <Switch.Content className="mc-toggle-content">
              <Label>{item.enabled ? "已启用" : "已停用"}</Label>
              <Switch.Control><Switch.Thumb /></Switch.Control>
            </Switch.Content>
          </Switch>
        </div>
      ))}
      <p className="mc-note" role="status">
        {notice || "仅本人可用。离线演示不会连接供应商。"}
      </p>
    </div>
  );
}

export function TextSettings() {
  return <Providers kind="text" />;
}
export function MediaSettings() {
  return <Providers kind="media" />;
}
