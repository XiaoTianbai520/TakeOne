/**
 * 工作台浮窗几何：把浮窗位置钳制在视口内并保留边距，
 * 保证拖拽、缩放窗口、切换桌面宽度后浮窗始终可见且不挤压画布布局。
 */
export interface FloatingPositionInput {
  left: number;
  top: number;
  width: number;
  height: number;
  viewportWidth: number;
  viewportHeight: number;
  margin?: number;
}

export interface FloatingPosition {
  left: number;
  top: number;
}

export interface FloatingDeltaInput {
  originLeft: number;
  originTop: number;
  originX: number;
  originY: number;
  clientX: number;
  clientY: number;
  width: number;
  height: number;
  viewportWidth: number;
  viewportHeight: number;
  margin?: number;
}

export function clampFloatingPosition(input: FloatingPositionInput): FloatingPosition {
  const margin = input.margin ?? 8;
  const maxLeft = Math.max(margin, input.viewportWidth - input.width - margin);
  const maxTop = Math.max(margin, input.viewportHeight - input.height - margin);
  return {
    left: Math.min(Math.max(margin, input.left), maxLeft),
    top: Math.min(Math.max(margin, input.top), maxTop),
  };
}

export function dragFloatingPosition(input: FloatingDeltaInput): FloatingPosition {
  return clampFloatingPosition({
    left: input.originLeft + input.clientX - input.originX,
    top: input.originTop + input.clientY - input.originY,
    width: input.width,
    height: input.height,
    viewportWidth: input.viewportWidth,
    viewportHeight: input.viewportHeight,
    margin: input.margin,
  });
}
