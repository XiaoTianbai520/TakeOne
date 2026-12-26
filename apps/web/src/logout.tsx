import { Button } from "@heroui/react";
import { LogOut } from "lucide-react";
import { useState } from "react";
import { errorText, logout } from "./session";

export function LogoutButton({ compact = false }: { compact?: boolean }) {
  const [error, setError] = useState("");
  return <>
    <Button variant="ghost" aria-label="退出登录" isIconOnly={compact} onPress={() => void logout().catch(reason => setError(errorText(reason)))}>
      <LogOut size={16} />{!compact && "退出登录"}
    </Button>
    {error && <p role="alert">{error}</p>}
  </>;
}
