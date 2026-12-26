import { Button, Label, ListBox, Select, Switch } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { mediaModelsKey } from "../mediaModels";
import { errorText, queryClient, request, useUser } from "../session";

export const base = "/api/comfyui";
export const instancePath = (id: string) => "/instances/" + encodeURIComponent(id);
export const workflowPath = (id: string) => "/workflows/" + encodeURIComponent(id);

export function useComfy<T>(path: string, refetchInterval?: number) {
  const { id } = useUser();
  return useQuery({
    queryKey: ["comfy", id, path],
    queryFn: ({ signal }) => request<T>({ url: base + path, signal }),
    gcTime: 0, refetchInterval,
  });
}

export function useAction() {
  const { id } = useUser();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  async function run(action: () => Promise<void>) {
    setPending(true);
    setError("");
    try {
      await action();
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["comfy", id] }),
        queryClient.invalidateQueries({ queryKey: mediaModelsKey(id) }),
      ]);
      setPending(false);
    }
  }
  return { pending, run, error: error && <p role="alert" className="wrap-anywhere text-sm text-danger">{error}</p> };
}

export function Choice({ label, value, options, change, disabled }: {
  label: string; value: string; options: Record<string, string>; change: (value: string) => void; disabled?: boolean;
}) {
  return <Select fullWidth value={value || null} onChange={key => { if (key !== null) change(String(key)); }}
    isDisabled={disabled} placeholder="请选择">
    <Label>{label}</Label>
    <Select.Trigger><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
    <Select.Popover><ListBox>
      {Object.entries(options).map(([id, text]) => <ListBox.Item key={id} id={id} textValue={text}>
        {text}<ListBox.ItemIndicator />
      </ListBox.Item>)}
    </ListBox></Select.Popover>
  </Select>;
}

export function Toggle({ label, value, change }: {
  label: string; value: boolean; change: (value: boolean) => void;
}) {
  return <Switch aria-label={label} isSelected={value} onChange={change}>
    <Switch.Content><Switch.Control><Switch.Thumb /></Switch.Control><Label>{label}</Label></Switch.Content>
  </Switch>;
}

export function Remove({ path, message, disabled, run }: {
  path: string; message: string; disabled: boolean; run: (fn: () => Promise<void>) => void;
}) {
  return <Button size="sm" variant="ghost" className="text-danger" isDisabled={disabled}
    onPress={() => {
      if (window.confirm(message)) run(() => request<void>({ method: "DELETE", url: base + path }));
    }}>删除</Button>;
}
