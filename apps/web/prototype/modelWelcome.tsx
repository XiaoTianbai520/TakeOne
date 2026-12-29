import { useState } from "react";
import { Button } from "@heroui/react";
import { ChevronLeft, ChevronRight, LogOut } from "lucide-react";
import logo from "@toonflow/assets/logo.svg";
import { covers } from "./media";
import { textPreset, type Provider } from "./modelCatalog";
import { ModelForm } from "./modelForm";

const shots = [
  { picture: covers[1], title: "海边的站台", script: "夏禾走到黄线外，停下来。" },
  { picture: covers[0], title: "海岬灯塔", script: "潮水退去，白色灯塔投下长长的影子。" },
  { picture: covers[2], title: "末班车", script: "远处，列车的汽笛声顺着海风飘来。" },
];

export function ModelWelcome({ enter, logout }: { enter: (p: Provider) => void; logout: () => void }) {
  const [index, setIndex] = useState(0);
  const shot = shots[index];
  return (
    <main className="mc mc-welcome">
      <div className="mc-sheet">
        <aside
          aria-label="示例分镜"
          style={{ backgroundImage: "url(" + shot.picture + ")", backgroundPosition: index === 1 ? "21% center" : "center" }}>
          <div className="mc-logo">
            <img src={logo} alt="" />
            TakeOne
          </div>
          <div className="mc-caption" aria-live="polite">
            <small>
              潮汐来信　/　镜头 {index + 1} · {shot.title}
            </small>
            <p>{shot.script}</p>
            <div>
              <Button isIconOnly variant="ghost" aria-label="上一镜" onPress={() => setIndex((index + shots.length - 1) % shots.length)}>
                <ChevronLeft size={17} />
              </Button>
              <Button isIconOnly variant="ghost" aria-label="下一镜" onPress={() => setIndex((index + 1) % shots.length)}>
                <ChevronRight size={17} />
              </Button>
            </div>
          </div>
        </aside>
        <section>
          <header>
            <h1>配置文本模型</h1>
            <Button size="sm" variant="ghost" onPress={logout}>
              <LogOut size={14} />
              退出登录
            </Button>
          </header>
          <p>为助手选择一个模型，开始写剧本、拆分镜头。</p>
          <ModelForm initial={textPreset()} others={[]} hello adding onSave={enter} />
        </section>
      </div>
    </main>
  );
}
