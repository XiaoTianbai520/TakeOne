import { Button, Modal } from "@heroui/react";
import { Upload as UploadIcon } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { Project } from "../projects";
import { errorText, queryClient, type AuthUser } from "../session";
import { uploadExternalMedia } from "./upload";

type Transfer = { file: File; key: string; projectId: number };

export function UploadButton({ projectId, projects, userId, onFinish, label = "上传媒体" }: {
  label?: string;
  projectId?: number; projects: Project[]; userId: number; onFinish: () => void;
}) {
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const input = useRef<HTMLInputElement>(null);
  const target = useRef<number>(undefined);
  const [choose, setChoose] = useState(false);
  const [progress, setProgress] = useState("");
  const [failed, setFailed] = useState<{ jobs: Transfer[]; reason: string }>();

  function pick(id: number) {
    target.current = id;
    setChoose(false);
    input.current?.click();
  }

  async function send(jobs: Transfer[]) {
    setFailed(undefined);
    let done = 0;
    for (const job of jobs) {
      if (queryClient.getQueryData<AuthUser>(["session"])?.id !== userId) return;
      setProgress("上传中 " + (done + 1) + "/" + jobs.length);
      try {
        await uploadExternalMedia(job.projectId, job.file, job.key);
        done++;
      } catch (error) {
        setFailed({ jobs: jobs.slice(done), reason: job.file.name + " · " + errorText(error) });
        break;
      }
    }
    setProgress("");
    if (mounted.current && done === jobs.length) onFinish();
  }

  return <>
    <input type="file" ref={input} hidden multiple accept="image/*,video/*,audio/*" onChange={event => {
      const files = Array.from(event.target.files ?? []);
      const projectId = target.current;
      event.target.value = "";
      if (projectId && files.length) void send(files.map(file => ({ file, projectId, key: crypto.randomUUID() })));
    }} />
    {failed && <>
      <span role="alert" title={failed.reason} className="max-w-52 truncate text-sm text-danger">{failed.reason}</span>
      <Button size="sm" onPress={() => void send(failed.jobs)}>重试</Button>
      <Button size="sm" variant="ghost" onPress={() => setFailed(undefined)}>取消</Button>
    </>}
    {!failed && <Button isDisabled={!!progress || !projects.length} onPress={() => projectId ? pick(projectId) : setChoose(true)}>
      <UploadIcon size={16} />{progress || label}
    </Button>}
    {choose && <Modal.Backdrop isOpen variant="opaque" onOpenChange={setChoose}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="选择上传项目">
          <Modal.CloseTrigger aria-label="取消" />
          <Modal.Heading>选择上传项目</Modal.Heading>
          <p className="my-3 text-sm text-muted">上传记录仅你可见。离开项目后将无法查看。</p>
          <Modal.Body>
            {projects.map(project => <Button variant="ghost" className="justify-start" key={project.id}
              onPress={() => pick(project.id)}><span className="truncate">{project.name}</span></Button>)}
          </Modal.Body>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}
