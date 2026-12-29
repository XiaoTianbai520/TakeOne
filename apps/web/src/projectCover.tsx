import { Folder } from "lucide-react";
import { useState } from "react";
import coast from "./covers/coast.jpg";
import night from "./covers/night.jpg";
import train from "./covers/train.jpg";
import { mediaCoverUrl } from "./library/upload";
import type { ListedProject } from "./projects";

const illustrations = [coast, night, train];

function sharedImage({ id, cover }: ListedProject) {
  if (!cover) return;
  if (cover.kind === "asset") return mediaCoverUrl(cover) + "?v=" + cover.version;
  // 画布媒体以不可变 ID 寻址，读取时仍须校验项目成员身份。
  return "/api/workspaces/files/read?" + new URLSearchParams({
    projectId: String(id), path: "assets/canvas-media/" + cover.id, expectedFileId: cover.id, expectedRevision: String(cover.version),
  });
}

export function ProjectCover({ project, owner }: { project: ListedProject; owner?: string }) {
  const image = sharedImage(project);
  const fallback = illustrations[(project.id - 1) % illustrations.length];
  return <div className="project-cover">
    <CoverImage key={image} image={image} fallback={fallback} />
    {owner && <span className="project-owner" title={owner + "（" + project.ownerUsername + "）"}>{owner}</span>}
    <span className="project-cover-badge">{project.canvasCount} 个画布</span>
  </div>;
}

function CoverImage({ image, fallback }: { image?: string; fallback: string }) {
  const [src, setSrc] = useState<string | undefined>(image ?? fallback);
  if (!src) return <Folder size={32} />;
  return <img src={src} alt="" loading="lazy" title={src === fallback ? "默认封面" : undefined}
    onError={() => setSrc(src === fallback ? undefined : fallback)} />;
}
