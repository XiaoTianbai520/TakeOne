import { Brand } from "./brand";
import { LogoutButton } from "./logout";
import { useUser } from "./session";
import { SettingsButton } from "./settings/dialog";

export function Home() {
  const user = useUser();
  return <main className="grid min-h-screen place-content-center justify-items-center gap-6">
    <Brand />
    <h1 className="text-2xl font-semibold">欢迎回来，{user.nickname}</h1>
    <div className="flex gap-2"><SettingsButton /><LogoutButton /></div>
  </main>;
}
