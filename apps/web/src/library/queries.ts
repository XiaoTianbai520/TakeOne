import { useInfiniteQuery } from "@tanstack/react-query";
import { request } from "../session";
import { generationUrl, type MediaItem } from "./history";
import { savedUrl } from "./personal";
import { uploadsKey, uploadsUrl } from "./upload";

type MediaPage = { items: MediaItem[]; total: number; page: number; size: number };

export function useLibraryMedia({ userId, saved, generated, membership, source, folder, mediaType, origin, usage, q }: {
  userId: number;
  saved?: boolean;
  generated: boolean;
  membership: string;
  source?: number;
  folder: string;
  mediaType: string;
  origin: string;
  usage?: { canvasFileId: string; subjectId: string };
  q?: string;
}) {
  return useInfiniteQuery({
    enabled: mediaType !== "subject",
    queryKey: [
      ...(saved ? [savedUrl, folder] : generated ? ["generationHistory"] : uploadsKey),
      userId,
      membership,
      source,
      mediaType,
      generated ? origin : "",
      usage,
      q,
    ],
    gcTime: 0,
    initialPageParam: 0,
    queryFn: ({ signal, pageParam }) => request<MediaPage>({
      url: saved ? savedUrl : generated ? generationUrl : uploadsUrl, signal,
      params: {
        ...usage,
        q,
        projectId: source,
        folderId: saved ? folder : undefined,
        mediaType: mediaType || undefined,
        origin: generated && origin ? origin : undefined,
        page: pageParam,
        size: 36,
      },
    }),
    getNextPageParam: last => (last.page + 1) * last.size < last.total ? last.page + 1 : undefined,
  });
}
