/** 预览弹窗内逐份切换的邻接计算（#24）：仅依据当前筛选结果列表。 */

export interface PreviewNavItem {
  id: string;
}

export interface PreviewNavState {
  index: number;
  total: number;
  prevId: string | null;
  nextId: string | null;
  positionLabel: string;
}

export function previewNavState(
  items: ReadonlyArray<PreviewNavItem>,
  activeId: string | null | undefined,
): PreviewNavState {
  const total = items.length;
  const index = activeId ? items.findIndex(item => item.id === activeId) : -1;
  if (index < 0) return { index: -1, total, prevId: null, nextId: null, positionLabel: "" };
  return {
    index,
    total,
    prevId: index > 0 ? items[index - 1].id : null,
    nextId: index < total - 1 ? items[index + 1].id : null,
    positionLabel: `第 ${index + 1} / ${total} 项`,
  };
}

export function stepPreviewId(
  items: ReadonlyArray<PreviewNavItem>,
  activeId: string | null | undefined,
  delta: -1 | 1,
): string | null {
  const state = previewNavState(items, activeId);
  if (state.index < 0) return null;
  return delta < 0 ? state.prevId : state.nextId;
}
