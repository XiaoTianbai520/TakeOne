import { Button, Modal } from "@heroui/react";
import { Trash2 } from "lucide-react";
import { useState } from "react";
import { errorText, request } from "../session";

type Impact = {
  token: string;
  expectedVersion: number;
  notice: string;
  blocking?: { code: string; message: string }[];
};

type Props = {
  label: string;
  name: string;
  url: string;
  version: number;
  onDeleted: () => void;
};

export function DeleteButton(props: Props) {
  const [target, select] = useState<Props & { plan: Impact }>();
  const [loading, setLoading] = useState(false);
  const [error, report] = useState("");
  async function prepare() {
    if (loading) return;
    setLoading(true);
    report("");
    try {
      const plan = await request<Impact>({ method: "POST", url: props.url + "/delete-confirmation" });
      select({ ...props, plan });
    } catch (reason) {
      report(errorText(reason));
    } finally {
      setLoading(false);
    }
  }
  return <>
    <Button variant="ghost" size="sm" className="text-danger" isDisabled={loading} onPress={() => void prepare()}>
      <Trash2 size={15} />{props.label}
    </Button>
    {error && <p role="alert" className="text-sm text-danger">{error}</p>}
    {target && <ConfirmDeletion {...target} close={() => select(undefined)} />}
  </>;
}

function ConfirmDeletion({ label, name, url, version, onDeleted, plan, close }: Props & {
  plan: Impact; close: () => void;
}) {
  const [error, report] = useState("");
  const [busy, setBusy] = useState(false);
  const [cancelFailed, setCancelFailed] = useState(false);
  const prepare = url + "/delete-confirmation";

  async function submit(remove: boolean) {
    if (busy) return;
    setBusy(true);
    report("");
    try {
      if (remove) {
        await request({ method: "DELETE", url, params: {
          expectedVersion: version, confirmationToken: plan.token, confirm: true,
        } });
        onDeleted();
      } else {
        await request({ method: "POST", url: prepare + "/" + plan.token + "/cancel" });
      }
      close();
    } catch (reason) {
      setCancelFailed(!remove);
      report(errorText(reason));
      setBusy(false);
    }
  }

  const stale = version !== plan.expectedVersion;
  const blocked = plan.blocking ?? [];
  function cancel() {
    if (busy) return;
    if (cancelFailed) close();
    else void submit(false);
  }
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && cancel()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="确认删除" className="nodrag nopan nowheel w-[460px]">
        <Modal.Heading>{label}？</Modal.Heading>
        <Modal.Body className="my-4 space-y-3 text-sm leading-6">
          <strong className="block wrap-anywhere">{name}</strong>
          <p>{plan.notice}</p>
          {stale && <p role="alert">内容已变更，请重新打开详情核对。</p>}
          {blocked.map(item => <p key={item.code} role="alert">{item.message}</p>)}
          {error && <p role="alert" className="text-danger">{error}</p>}
        </Modal.Body>
        <Modal.Footer>
          <Button variant="secondary" isDisabled={busy} onPress={cancel}>{cancelFailed ? "关闭" : "取消"}</Button>
          <Button variant="danger" isDisabled={busy || cancelFailed || stale || !!blocked.length}
            onPress={() => void submit(true)}>确认删除</Button>
        </Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
