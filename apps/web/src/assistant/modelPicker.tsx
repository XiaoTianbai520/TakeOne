import { ModelIcon } from "../modelIcon";
import { Button, Dropdown } from "@heroui/react";
import { ChevronDown } from "lucide-react";
import { useSettings } from "../settings/store";
import { protocols, providers, supportsWritingInput, writingInputs } from "../settings/providers";
import type { ModelChoice } from "./runtime";

export function useTextModels(mode?: "writing") {
  return providers(useSettings()).flatMap(provider => {
    if (!provider.enabled) return [];
    if (mode === "writing" && (!provider.apiKey?.trim() || !provider.apiUrl?.trim() ||
        !protocols.includes(provider.protocol))) return [];
    return provider.models.filter(model => !mode || (model.id && model.id === model.id.trim())).map(model => ({
      providerId: provider.id, modelId: model.id, label: model.label || model.id, provider: provider.label,
      writingInputs: writingInputs.filter(input => supportsWritingInput(provider.protocol, input) &&
        Array.isArray(model.writingInputs) && model.writingInputs.includes(input)),
    }));
  });
}

type Models = ReturnType<typeof useTextModels>;

export function ModelPicker({ models, model, choose, disabled }: {
  models: Models; model?: Models[number]; choose: (item: ModelChoice) => void; disabled?: boolean;
}) {
  return <Dropdown>
    <Button size="sm" variant="ghost" className="model-trigger" aria-label="选择文本模型" isDisabled={disabled || !models.length}>
      {model && <ModelIcon id={model.modelId} />}
      <span className="max-w-28 truncate">{model?.label || "模型不可用"}</span><ChevronDown size={14} />
    </Button>
    <Dropdown.Popover placement="top start">
      <Dropdown.Menu aria-label="文本模型">
        {models.map(item => <Dropdown.Item key={JSON.stringify([item.providerId, item.modelId])}
          textValue={item.label} onAction={() => choose({ providerId: item.providerId, modelId: item.modelId })}>
          <ModelIcon id={item.modelId} /><span className="truncate">{item.label} · {item.provider}</span>
        </Dropdown.Item>)}
      </Dropdown.Menu>
    </Dropdown.Popover>
  </Dropdown>;
}
