import { Button } from "@heroui/react";
import { useState } from "react";
import { useUser } from "../session";
import { useCanvas, useEditor } from "./editor";
import { label } from "./node";
import { referenceOf, subjectReferences, updateSubjectReference, validDuration, type Subject, type SubjectReference } from "./subject";

function UpdateChoice({ id, pinned, role }: { id: string; pinned: SubjectReference; role: string }) {
  const editor = useEditor();
  const user = useUser();
  const source = useCanvas(state => state.document.nodes.find(node => node.id === pinned.sourceId));
  const key = "takeOne.subjectChoice." + JSON.stringify([user.id, editor.files.projectId, editor.path, id, pinned.sourceId]);
  const [acknowledged, acknowledge] = useState(() => sessionStorage.getItem(key));
  const candidate = source && referenceOf(source);
  if (!source || !candidate || candidate.ref.file.url === pinned.file.url) return null;
  const url = candidate.ref.file.url;
  const version = JSON.stringify([pinned.file.url, url]);
  const kept = acknowledged === version;
  const valid = validDuration(candidate.kind, candidate.durationMs);
  const title = role + " · " + label(source);
  return <section aria-label={title} className="nodrag nopan mx-2 mt-2 rounded-xl bg-default p-2 text-xs">
    <div className="truncate text-muted" title={title}>{title}</div>
    <div className="mt-1 flex items-center gap-1">
      <span className="mr-auto" role="status">{kept ? "已保留原结果" : "上游有新结果"}</span>
      {!kept && <Button size="sm" variant="ghost" onPress={() => {
        sessionStorage.setItem(key, version);
        acknowledge(version);
      }}>保留</Button>}
      <Button size="sm" isDisabled={!valid} onPress={() => editor.edit(
        current => updateSubjectReference(current, id, pinned, url), true)}>更新</Button>
    </div>
    {!valid && <p className="mt-1 text-muted">{candidate.kind === "audio" ? "音色需为 2–5 秒" : "视频需为 2–15 秒"}</p>}
  </section>;
}

export function SubjectUpdates({ id, subject }: { id: string; subject: Subject }) {
  return subjectReferences(subject).map((item, index) => {
    if (!item.sourceId) return null;
    const role = subject.video ? "独立视频" : item === subject.voice ? "音色" : index ? "辅助图 " + index : "主图";
    return <UpdateChoice key={item.sourceId} id={id} pinned={item} role={role} />;
  });
}
