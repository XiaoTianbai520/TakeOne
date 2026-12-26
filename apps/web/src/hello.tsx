import { Button } from "@heroui/react";
import { useState } from "react";
import { Brand } from "./brand";
import { LogoutButton } from "./logout";
import { refreshSession } from "./session";
import { ProviderForm } from "./settings/providerForm";
import { providers } from "./settings/providers";
import { useSettings } from "./settings/store";

export function Hello() {
  const existing = providers(useSettings());
  const [selected, select] = useState<string>();
  return <main className="grid min-h-screen place-items-center py-5">
    <div className="grid w-[640px] gap-4">
      <header className="flex items-center justify-between"><Brand /><LogoutButton /></header>
      <div>
        <h1 className="text-2xl font-semibold">配置文本模型</h1>
        <p className="mt-1 text-sm text-muted">助手将使用你的模型来创作。密钥仅供本人使用，之后可以在设置中修改。</p>
      </div>
      {existing.length > 0 && <div className="flex flex-wrap items-center gap-2 text-sm">
        <Button variant={!selected ? "secondary" : "ghost"} onPress={() => select(undefined)}>新增供应商</Button>
        {existing.map(item => <Button key={item.id} variant={selected === item.id ? "secondary" : "ghost"}
          onPress={() => select(item.id)}>配置并启用 {item.label}</Button>)}
      </div>}
      <ProviderForm key={selected} original={existing.find(item => item.id === selected)} onboarding onSaved={refreshSession} />
    </div>
  </main>;
}
