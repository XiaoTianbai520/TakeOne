export function confirmDiscardSkill(panel: HTMLElement | null) {
  return !panel?.querySelector("[data-unsaved]") || window.confirm("技能文件有未保存的修改。放弃修改？");
}
