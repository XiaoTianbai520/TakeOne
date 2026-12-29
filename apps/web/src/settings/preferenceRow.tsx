import { Label, Switch } from "@heroui/react";
import { Check } from "lucide-react";

type Props = {
  label: string;
  description: string;
  selected: boolean;
  onChange: (value: boolean) => void;
};

export function PreferenceRow({ label, description, selected, onChange }: Props) {
  return <Switch className="settings-option" aria-label={label} isSelected={selected} onChange={onChange}>
    <Switch.Content className="settings-option-content">
      <span>
        <Label className="settings-option-label">{label}</Label>
        <span className="settings-description">{description}</span>
      </span>
      <span aria-hidden className="settings-check">{selected && <Check size={15} strokeWidth={3} />}</span>
    </Switch.Content>
  </Switch>;
}
