import { Button, Label, ListBox, ProgressBar, Select } from "@heroui/react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { useState } from "react";
import {
  FFMPEG_API_PATHS, FFMPEG_MODE_DESCRIPTIONS, FFMPEG_PHASE_LABELS, FFMPEG_TOOL_NAMES,
  canCancelFfmpegDownload, canStartFfmpegDownload, ffmpegDownloadPercentage, formatFfmpegBytes,
  isFfmpegBusy, isFfmpegFullStatus, pickFfmpegSourceId,
  type FfmpegDownloadState, type FfmpegStatus, type FfmpegStatusOutcome,
} from "../../../web/src/lib/ffmpegStatus";
import { errorText, queryClient, refreshSession, request, useUser } from "../session";

export function CompositionEnvironment() {
  const user = useUser();
  const queryKey = ["ffmpegStatus", user.id];
  const [preferred, setPreferred] = useState("");
  const status = useQuery({
    queryKey, gcTime: 0,
    queryFn: async ({ signal }) => {
      // 下载期间只查进度。进入终态后再重新探测服务器工具。
      const previous = queryClient.getQueryData<FfmpegStatus>(queryKey);
      if (previous && isFfmpegBusy(previous.download.phase)) {
        const download = await request<FfmpegDownloadState>({ url: FFMPEG_API_PATHS.progress, signal });
        if (isFfmpegBusy(download.phase)) return { ...previous, download };
      }
      const result = await request<FfmpegStatusOutcome>({ url: FFMPEG_API_PATHS.status, signal });
      if (!isFfmpegFullStatus(result)) {
        void refreshSession();
        throw new Error("需要系统管理员权限");
      }
      return result;
    },
    refetchInterval: query => query.state.data && isFfmpegBusy(query.state.data.download.phase) && !query.state.error ? 1000 : false,
  });
  const change = useMutation({
    mutationFn: (source: string | null) => request<FfmpegDownloadState>({
      method: "POST", url: source ? FFMPEG_API_PATHS.download : FFMPEG_API_PATHS.cancel, data: source ? { source } : {},
    }),
    onSettled: () => queryClient.invalidateQueries({ queryKey }),
  });
  if (status.isPending) return <p role="status">正在检测合成环境…</p>;
  if (status.isError) return <p role="alert">{errorText(status.error)} <Button onPress={() => void status.refetch()}>重试</Button></p>;
  const info = status.data;
  const { download } = info;
  const selected = pickFfmpegSourceId(info, preferred);
  const selectedSource = info.sources.find(source => source.id === selected);
  const busy = isFfmpegBusy(download.phase);
  const manageable = user.role === "admin";
  const canDownload = canStartFfmpegDownload({
    manageable, status: info, selectedSource, busy, loading: status.isFetching, submitting: change.isPending,
  });
  const installed = info.tools.ffmpeg.origin === "download" || download.phase === "completed";
  return <div className="grid gap-4 text-sm">
    <div className="flex items-center justify-between">
      <h3 className="font-medium">服务器 FFmpeg · {info.ready ? "已就绪" : "待配置"}</h3>
      <Button size="sm" variant="secondary" isDisabled={status.isFetching || change.isPending}
        onPress={() => void status.refetch()}>重新检测</Button>
    </div>
    <p className="text-muted">{FFMPEG_MODE_DESCRIPTIONS[info.config.mode]} 运行方式由服务器部署配置决定。</p>
    {!info.supported ? <p>当前平台暂不提供下载，请通过部署配置使用系统安装版。</p> :
      <div className="flex items-end gap-3">
        <Select className="flex-1" value={selected || null} isDisabled={!selected || busy || change.isPending}
          placeholder="没有可用线路" onChange={id => setPreferred(String(id))}>
          <Label>FFmpeg 下载源</Label>
          <Select.Trigger><Select.Value /><Select.Indicator /></Select.Trigger>
          <Select.Popover>
            <ListBox>{info.sources.filter(source => source.available).map(source =>
              <ListBox.Item key={source.id} id={source.id} textValue={source.label}>{source.label}</ListBox.Item>)}</ListBox>
          </Select.Popover>
        </Select>
        <Button isDisabled={!canDownload} onPress={() => change.mutate(selected)}>
          {busy ? FFMPEG_PHASE_LABELS[download.phase] : download.phase === "error" ? "重试安装" : installed ? "重新安装" : "下载并安装"}
        </Button>
        {canCancelFfmpegDownload({ manageable, busy, phase: download.phase }) &&
          <Button variant="secondary" isDisabled={change.isPending} onPress={() => change.mutate(null)}>取消下载</Button>}
      </div>}
    {info.supported && selectedSource && <p className="text-muted">{selectedSource.description}{" "}
      {selectedSource.homepage && <a href={selectedSource.homepage} target="_blank" rel="noopener noreferrer" className="underline">来源网站</a>}
    </p>}
    {busy ? <ProgressBar aria-label="下载进度" value={ffmpegDownloadPercentage(download)} isIndeterminate={!download.total}>
      <Label>{download.file} {formatFfmpegBytes(download.received)}{download.total ? " / " + formatFfmpegBytes(download.total) : ""}</Label>
      {download.total ? <ProgressBar.Output /> : null}
      <ProgressBar.Track><ProgressBar.Fill /></ProgressBar.Track>
    </ProgressBar> : download.phase !== "idle" && <p role="status">{FFMPEG_PHASE_LABELS[download.phase]}</p>}
    {(change.isError || download.error) && <p role="alert" className="text-danger">{change.isError ? errorText(change.error) : download.error}</p>}
    <div className="grid gap-1 break-all border-t border-border pt-4">
      <p>{info.platform} / {info.arch} · {info.target} {info.version}</p>
      <code className="text-xs text-muted">{info.directory}</code>
    </div>
    {FFMPEG_TOOL_NAMES.map(name => {
      const tool = info.tools[name];
      return <div key={name} className="grid gap-1 break-all">
        <p><strong>{name}</strong> · {tool.version ? tool.origin === "download" ? "下载版" : "系统安装版" : "不可用"}</p>
        <p>{tool.version || tool.error}</p>
        <code className="text-xs text-muted">{tool.path}</code>
      </div>;
    })}
  </div>;
}
