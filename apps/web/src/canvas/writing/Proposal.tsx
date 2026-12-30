import { Button } from "@heroui/react";
import { useEffect, useRef } from "react";
import { Overlay } from "../overlay";
import type { Proposal as Suggestion } from "./state";
import type { useWriting } from "./useWriting";

type ProposalView = Pick<ReturnType<typeof useWriting>, "body" | "message" | "busy" | "conflict" | "dismiss" | "accept">;

export function Proposal({ proposal, writing }: { proposal: Suggestion; writing: ProposalView }) {
  const { body, message, busy, conflict, dismiss, accept } = writing;
  const replacement = useRef<HTMLElement>(null);
  useEffect(() => {
    const first = replacement.current?.getClientRects()[0];
    const panel = replacement.current?.parentElement;
    if (!first || !panel) return;
    // 只滚动建议正文。多行替换从首行开始读，保留前文作为对照。
    panel.scrollTop += first.top - panel.getBoundingClientRect().top - panel.clientHeight / 4;
  },[proposal]);
  const part = proposal.source.range;
  return <Overlay title="修改建议" close={dismiss}>
    <p className="nc-proposal">{part ? <>
      {proposal.before.slice(0,part.start)}
      <mark ref={replacement} className="bg-accent/25 text-inherit underline decoration-accent">{proposal.text}</mark>
      {proposal.before.slice(part.end)}
    </> : proposal.text}</p>
    {message && <p role="alert">{message}</p>}
    {conflict && <details><summary>对照原文和最新正文</summary>
      <h4 className="mt-3 mb-1 font-semibold">原文</h4>
      <p className="nc-proposal">{proposal.before || "暂无原文"}</p>
      <h4 className="mt-3 mb-1 border-t border-border pt-3 font-semibold">最新正文</h4>
      <p className="nc-proposal">{body.isFetching ? "正在读取…" : body.isError ? "正文读取失败" : body.data?.text || "暂无正文"}</p>
    </details>}
    <footer className="nc-row">
      <small>{part ? "选段修改" : "全文修改"}</small>
      <Button variant="ghost" isDisabled={busy} onClick={dismiss}>放弃</Button>
      <Button variant="ghost" isDisabled={!accept} className="nc-primary" onClick={accept}>接受</Button>
    </footer>
  </Overlay>;
}
