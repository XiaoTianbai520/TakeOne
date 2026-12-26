import { XMarkdown } from "@ant-design/x-markdown";
import manual from "../../../../docs/userManual.md?raw";

export default function Help() {
  return <article className="manual">
    <XMarkdown content={manual} escapeRawHtml />
  </article>;
}
