import { Button } from "@heroui/react";
import { LogOut } from "lucide-react";
import { useState } from "react";
import { errorText, logout } from "./session";

export function LogoutButton() {
  const [error, setError] = useState("");
  return <>
    <Button variant="ghost" onPress={() => void logout().catch(reason => setError(errorText(reason)))}>
      <LogOut size={16} />退出登录
    </Button>
    {error && <p role="alert">{error}</p>}
  </>;
}
