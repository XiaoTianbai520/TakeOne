import { defineStore } from "pinia";
import { reactive, watch } from "vue";
import { currentUser } from "./auth";
import { assetsApi, type AssetFilters, type AssetFolder, type AssetItemVO, type AssetTag, type LibraryScope } from "@/lib/assetsApi";

export function defaultFilters(): AssetFilters {
  return { mediaType: "all", tagIds: [], query: "", sort: "newest" };
}

function createLibrary(library: LibraryScope) {
  return {
    library,
    filters: defaultFilters(),
    folders: [] as AssetFolder[],
    tags: [] as AssetTag[],
    items: [] as AssetItemVO[],
    view: "grid" as "grid" | "list",
    trash: false,
    page: 1,
    pageSize: 12,
    total: 0,
    loading: false,
    failed: false,
    catalogFailed: false,
    mediaRevision: 0,
    mediaRevisions: {} as Record<string, number>,
  };
}

export type LibraryState = ReturnType<typeof createLibrary>;

export const useAssetLibraryStore = defineStore("assetLibrary", () => {
  const libraries = reactive<Record<string, LibraryState>>({});
  const requests = new Map<LibraryState, AbortController>();
  const versions = new WeakMap<LibraryState, number>();

  function libraryFor(scope: LibraryScope) {
    const key = scope.scope === "personal" ? "personal" : `project:${scope.projectId}`;
    libraries[key] ??= createLibrary({ ...scope });
    return libraries[key]!;
  }

  watch(() => currentUser.value?.id, () => {
    for (const controller of requests.values()) controller.abort();
    requests.clear();
    for (const key of Object.keys(libraries)) delete libraries[key];
  }, { flush: "sync" });

  async function loadCatalog(state: LibraryState) {
    const version = (versions.get(state) ?? 0) + 1;
    versions.set(state, version);
    try {
      const [folders, tags] = await Promise.all([assetsApi.folders(state.library), assetsApi.tags(state.library)]);
      if (versions.get(state) !== version) return;
      state.folders = folders;
      state.tags = tags;
      state.catalogFailed = false;
    } catch {
      if (versions.get(state) === version) state.catalogFailed = true;
    }
  }

  async function loadPage(state: LibraryState) {
    requests.get(state)?.abort();
    const request = new AbortController();
    requests.set(state, request);
    state.loading = true;
    state.failed = false;
    const { library, page, pageSize, trash } = state;
    try {
      const result = trash
        ? await assetsApi.trash(library, page, pageSize, request.signal)
        : await assetsApi.list(library, state.filters, page, pageSize, request.signal);
      if (request.signal.aborted) return;
      const lastPage = Math.max(1, Math.ceil(result.total / pageSize));
      if (page > lastPage) {
        state.page = lastPage;
        return;
      }
      state.items = result.items;
      state.total = result.total;
    } catch {
      if (!request.signal.aborted) {
        state.failed = true;
        state.items = [];
        state.total = 0;
      }
    } finally {
      if (requests.get(state) === request) {
        requests.delete(state);
        state.loading = false;
      }
    }
  }

  function invalidate(library: LibraryScope, affected?: string[] | "all") {
    const state = libraryFor(library);
    if (affected === "all") {
      state.mediaRevision++;
      state.mediaRevisions = {};
    } else if (affected) {
      for (const id of affected) state.mediaRevisions[id] = (state.mediaRevisions[id] ?? 0) + 1;
    }
    void loadPage(state);
    void loadCatalog(state);
  }

  return { libraries, libraryFor, loadCatalog, loadPage, invalidate };
});
