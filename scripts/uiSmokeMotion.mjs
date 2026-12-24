export function assertCondition(condition, message) {
  if (!condition) throw new Error(`UI Smoke 断言失败: ${message}`);
}

export async function startFrameSampler(page) {
  await page.evaluate(() => {
    window.__uiSmokeSampling = true;
    window.__uiSmokeFrames = [];
    const startedAt = performance.now();
    const round = (value) => Math.round(value * 100) / 100;
    const rectOf = (el) => {
      if (!el) return null;
      const rect = el.getBoundingClientRect();
      if (!rect.width && !rect.height) return null;
      return { x: round(rect.x), y: round(rect.y), w: round(rect.width), h: round(rect.height) };
    };
    const centerOf = (el) => {
      if (!el) return null;
      const rect = el.getBoundingClientRect();
      if (!rect.width && !rect.height) return null;
      return { x: round(rect.x + rect.width / 2), y: round(rect.y + rect.height / 2) };
    };
    const propertyTransitionOf = (el, prop) => {
      const animation = el?.getAnimations?.().find((item) => item.transitionProperty === prop);
      if (!animation) return null;
      return {
        duration: Number(animation.effect?.getTiming?.().duration ?? 0),
        currentTime: Number(animation.currentTime ?? 0),
      };
    };
    const scaleDeviationOf = (el) => {
      const transform = getComputedStyle(el).transform;
      if (!transform || transform === "none") return 0;
      const match = transform.match(/^matrix\(([^)]+)\)$/);
      if (!match) return 0;
      const parts = match[1].split(",").map((value) => Number(value.trim()));
      const scaleX = Math.hypot(parts[0] ?? 1, parts[1] ?? 0);
      const scaleY = Math.hypot(parts[2] ?? 0, parts[3] ?? 1);
      return round(Math.max(Math.abs(scaleX - 1), Math.abs(scaleY - 1)));
    };
    const sample = () => {
      if (!window.__uiSmokeSampling) return;
      const sidebarEl = document.querySelector(".homeSidebar");
      const brandWord = document.querySelector(".homeSidebar .brandWord");
      const settingsLabel = document.querySelector(".sidebarActionItem .navLabel");
      const agent = document.querySelector("#agentPanel");
      const agentInner = agent?.querySelector(".agent");
      const canvasEl = document.querySelector(".canvasPanel");
      const islandTopRightEl = document.querySelector(".islandTopRight");
      const islandTopCenterEl = document.querySelector(".islandTopCenter");
      const projectViewport = document.querySelector(".projectItemsViewport") || document.querySelector(".projectItems");
      const scopeSegmented = document.querySelector(".projectList .sectionHeader .springSegmented");
      const scopeIndicator = scopeSegmented?.querySelector(".segmentIndicator");
      window.__uiSmokeFrames.push({
        t: round(performance.now() - startedAt),
        sidebar: rectOf(sidebarEl),
        sidebarWidthTransition: propertyTransitionOf(sidebarEl, "width"),
        brandWord: brandWord ? { rect: rectOf(brandWord), opacity: Number(getComputedStyle(brandWord).opacity) } : null,
        settingsLabel: settingsLabel ? { rect: rectOf(settingsLabel), opacity: Number(getComputedStyle(settingsLabel).opacity) } : null,
        brandMark: centerOf(document.querySelector(".homeSidebar .brandMark")),
        settingsIcon: centerOf(document.querySelector(".sidebarActionItem .navIconSlot")),
        segmentIcon: centerOf(document.querySelector(".sidebarNav .segmentIcon")),
        accountAvatar: centerOf(document.querySelector(".homeSidebar .accountTrigger .avatar")),
        agent: rectOf(agent),
        agentOpacity: agent ? Number(getComputedStyle(agent).opacity) : 0,
        agentInnerDisplay: agentInner ? getComputedStyle(agentInner).display : null,
        agentFloating: Boolean(agent?.classList.contains("floating")),
        islandTopRight: rectOf(islandTopRightEl),
        islandTopRightRightTransition: propertyTransitionOf(islandTopRightEl, "right"),
        islandTopCenter: rectOf(islandTopCenterEl),
        canvas: rectOf(canvasEl),
        projectViewport: rectOf(projectViewport),
        scopeTrack: rectOf(scopeSegmented),
        scopeIndicator: rectOf(scopeIndicator),
        cards: Array.from(document.querySelectorAll(".projectItems .projectCard")).map((el) => ({
          name: el.querySelector(".projectName")?.textContent?.trim() ?? "",
          rect: rectOf(el),
          opacity: Number(getComputedStyle(el).opacity),
          scaleDeviation: scaleDeviationOf(el),
        })),
        views: Array.from(document.querySelectorAll(".homeCanvas, .projectsCanvas")).map((el) => ({
          name: el.classList.contains("homeCanvas") ? "home" : "projects",
          opacity: Number(getComputedStyle(el).opacity),
        })),
      });
      window.__uiSmokeFrame = requestAnimationFrame(sample);
    };
    window.__uiSmokeFrame = requestAnimationFrame(sample);
  });
}

export async function readFrameSampler(page, durationMs) {
  await page.waitForTimeout(durationMs);
  return page.evaluate(() => {
    window.__uiSmokeSampling = false;
    if (window.__uiSmokeFrame) cancelAnimationFrame(window.__uiSmokeFrame);
    return window.__uiSmokeFrames || [];
  });
}

function overlappingCardPairs(cards) {
  const pairs = [];
  const visible = cards.filter((card) => card.rect && card.opacity > 0.02);
  for (let i = 0; i < visible.length; i += 1) {
    for (let j = i + 1; j < visible.length; j += 1) {
      const a = visible[i];
      const b = visible[j];
      const overlapW = Math.min(a.rect.x + a.rect.w, b.rect.x + b.rect.w) - Math.max(a.rect.x, b.rect.x);
      const overlapH = Math.min(a.rect.y + a.rect.h, b.rect.y + b.rect.h) - Math.max(a.rect.y, b.rect.y);
      if (overlapW > 2 && overlapH > 2) pairs.push(`${a.name}×${b.name}`);
    }
  }
  return pairs;
}

function longestBlankWindowMs(frames) {
  let longest = 0;
  let blankStartedAt = null;
  for (const frame of frames) {
    const hasVisibleCanvas = frame.views.some((view) => view.opacity > 0.05);
    if (hasVisibleCanvas) {
      blankStartedAt = null;
      continue;
    }
    if (blankStartedAt === null) blankStartedAt = frame.t;
    longest = Math.max(longest, frame.t - blankStartedAt);
  }
  if (blankStartedAt !== null && frames.length) longest = Math.max(longest, frames[frames.length - 1].t - blankStartedAt);
  return longest;
}

function assertTransitionObserved(frames, transitionKey, propertyLabel, theme, label, minDuration) {
  const transitions = frames.map((frame) => frame[transitionKey]).filter(Boolean);
  const transitionDuration = Math.max(0, ...transitions.map((item) => item.duration));
  assertCondition(
    transitionDuration >= minDuration,
    `[${theme}] ${label} 未观察到预期的 ${propertyLabel} 过渡 (${transitionDuration}ms < ${minDuration}ms)`,
  );
  const activeSeen = transitions.some(
    (item) => item.duration >= minDuration && item.currentTime > 0 && item.currentTime < item.duration,
  );
  assertCondition(activeSeen, `[${theme}] ${label} ${propertyLabel} 过渡未处于运行中采样到`);
  return transitionDuration;
}

export async function verifyViewSwitchMotion(page, theme) {
  for (const [label, trigger, targetSelector] of [
    ["首页→项目页", page.locator(".homeCanvas").getByRole("button", { name: "更多", exact: true }), ".projectsCanvas"],
    ["项目页→首页", page.locator(".sidebarNav").getByRole("tab", { name: "首页", exact: true }), ".homeCanvas"],
  ]) {
    await startFrameSampler(page);
    await trigger.click();
    const frames = await readFrameSampler(page, 500);
    assertCondition(frames.length > 10, `[${theme}] ${label} 未采集到足够动画帧 (${frames.length})`);
    const blankMs = longestBlankWindowMs(frames);
    assertCondition(blankMs <= 120, `[${theme}] ${label} 出现 ${Math.round(blankMs)}ms 的全透明空窗（上限 120ms）`);
    await page.waitForSelector(targetSelector, { timeout: 8000 });
    await page.waitForTimeout(240);
  }
}

function assertSidebarTransition(frames, theme, label, direction) {
  const samples = frames.filter((frame) => frame.sidebar);
  assertCondition(samples.length > 12, `[${theme}] ${label} 未采集到足够动画帧 (${samples.length})`);
  const startW = samples[0].sidebar.w;
  const endW = samples[samples.length - 1].sidebar.w;
  const delta = endW - startW;
  assertCondition(
    Math.abs(delta) >= 100 && Math.sign(delta) === direction,
    `[${theme}] ${label} 侧栏宽度变化不符合预期 (${startW} → ${endW})`,
  );

  assertTransitionObserved(samples, "sidebarWidthTransition", "width", theme, label, 240);

  const intermediateFrames = samples.filter((frame) =>
    direction < 0
      ? frame.sidebar.w < startW - 6 && frame.sidebar.w > endW + 6
      : frame.sidebar.w > startW + 6 && frame.sidebar.w < endW - 6,
  );
  assertCondition(
    intermediateFrames.length >= 2,
    `[${theme}] ${label} 侧栏宽度缺少平滑中间帧 (${startW} → ${endW}，仅 ${intermediateFrames.length} 帧)；采样: ${samples.slice(0, 20).map((f) => `${Math.round(f.t)}ms=${f.sidebar.w}`).join(" ")}`,
  );

  const widths = samples.map((frame) => frame.sidebar.w);
  const limitLow = Math.min(startW, endW) - 1;
  const limitHigh = Math.max(startW, endW) + 1;
  const overshooting = widths.filter((width) => width < limitLow || width > limitHigh);
  assertCondition(
    overshooting.length === 0,
    `[${theme}] ${label} 侧栏宽度越过起止边界过冲/回弹 (${Math.min(...widths)} ~ ${Math.max(...widths)}px，目标区间 ${Math.min(startW, endW)} ~ ${Math.max(startW, endW)}px)`,
  );

  for (const [key, iconLabel] of [
    ["brandMark", "品牌徽标"],
    ["segmentIcon", "首页/项目"],
    ["settingsIcon", "设置"],
    ["accountAvatar", "账号头像"],
  ]) {
    const xs = samples.map((frame) => frame[key]?.x).filter((x) => typeof x === "number");
    assertCondition(xs.length > 10, `[${theme}] ${label} 未采到${iconLabel}位置`);
    const spread = Math.max(...xs) - Math.min(...xs);
    assertCondition(
      spread <= 3,
      `[${theme}] ${label} 侧栏${iconLabel}横向跳位 (x 范围 ${Math.min(...xs)} ~ ${Math.max(...xs)}，跨度 ${spread.toFixed(1)}px)`,
    );
  }

  for (const [key, textLabel] of [
    ["brandWord", "品牌字"],
    ["settingsLabel", "设置文字"],
  ]) {
    if (direction < 0) {
      const vanishedEarly = samples.filter(
        (frame) =>
          frame.sidebar.w > endW + 12 &&
          (!frame[key] || !frame[key].rect || frame[key].rect.w <= 0.5),
      );
      assertCondition(
        vanishedEarly.length === 0,
        `[${theme}] ${label} ${textLabel}在侧栏收起前直接消失（${vanishedEarly.length} 帧）`,
      );
    }
    const fadingFrames = samples.filter(
      (frame) => frame[key] && frame[key].opacity > 0.05 && frame[key].opacity < 0.95,
    );
    assertCondition(fadingFrames.length >= 2, `[${theme}] ${label} ${textLabel}未随侧栏宽度渐变 (${fadingFrames.length} 帧)`);
    if (direction > 0) {
      const finalText = samples[samples.length - 1][key];
      assertCondition(
        finalText && finalText.opacity >= 0.95 && finalText.rect && finalText.rect.w > 16,
        `[${theme}] ${label} 完成后${textLabel}未恢复显示`,
      );
    }
  }
}

export async function verifySidebarMotion(page, theme) {
  await startFrameSampler(page);
  await page.locator(".homeSidebar").getByRole("button", { name: "收起侧栏", exact: true }).click();
  let frames = await readFrameSampler(page, 520);
  assertSidebarTransition(frames, theme, "收起侧栏", -1);
  await page.waitForTimeout(120);

  await startFrameSampler(page);
  await page.getByRole("button", { name: "展开侧栏", exact: true }).click();
  frames = await readFrameSampler(page, 520);
  assertSidebarTransition(frames, theme, "展开侧栏", 1);
  await page.waitForTimeout(160);
}

function assertCardsFreeOfOverlapAndStretch(frames, theme, label, { checkOverflow = false, allowedNamesAfter220 = null } = {}) {
  const overlaps = [];
  const overflows = [];
  const stretched = [];
  const lingering = [];
  for (const frame of frames) {
    for (const pair of overlappingCardPairs(frame.cards)) overlaps.push(`${frame.t}ms ${pair}`);
    for (const card of frame.cards) {
      if (card.scaleDeviation > 0.03) stretched.push(`${frame.t}ms ${card.name}(${card.scaleDeviation})`);
      if (checkOverflow && card.rect && frame.projectViewport && card.opacity > 0.05) {
        const vp = frame.projectViewport;
        if (card.rect.x < vp.x - 2 || card.rect.x + card.rect.w > vp.x + vp.w + 2) {
          overflows.push(`${frame.t}ms ${card.name} x=[${card.rect.x},${card.rect.x + card.rect.w}] vp=[${vp.x},${vp.x + vp.w}]`);
        }
      }
      if (allowedNamesAfter220 && frame.t >= 220 && card.opacity > 0.02 && !allowedNamesAfter220.includes(card.name)) {
        lingering.push(`${frame.t}ms ${card.name}`);
      }
    }
  }
  assertCondition(!overlaps.length, `[${theme}] ${label} 卡片发生重叠: ${overlaps.slice(0, 3).join("; ")}`);
  assertCondition(!stretched.length, `[${theme}] ${label} 卡片发生缩放拉伸: ${stretched.slice(0, 3).join("; ")}`);
  if (checkOverflow) assertCondition(!overflows.length, `[${theme}] ${label} 卡片越出容器横向边界: ${overflows.slice(0, 3).join("; ")}`);
  if (allowedNamesAfter220) assertCondition(!lingering.length, `[${theme}] ${label} 退场卡片仍停留: ${lingering.slice(0, 3).join("; ")}`);
}

async function assertOwnershipFilter(page, theme, tabName, expectedNames, expectHeightTransition) {
  await startFrameSampler(page);
  await page.locator(".projectList .sectionHeader").getByRole("tab", { name: tabName, exact: true }).click();
  const frames = await readFrameSampler(page, 520);
  assertCondition(frames.length > 10, `[${theme}] 筛选「${tabName}」未采集到足够帧 (${frames.length})`);
  assertCardsFreeOfOverlapAndStretch(frames, theme, `筛选「${tabName}」`, { allowedNamesAfter220: expectedNames });

  if (expectHeightTransition) {
    const heights = frames.map((frame) => frame.projectViewport?.h).filter((h) => typeof h === "number");
    assertCondition(heights.length > 8, `[${theme}] 筛选「${tabName}」未采集到容器高度`);
    const startH = heights[0];
    const endH = heights[heights.length - 1];
    assertCondition(
      Math.abs(endH - startH) >= 40,
      `[${theme}] 筛选「${tabName}」容器高度差不足预期 (${startH} → ${endH})`,
    );
    const low = Math.min(startH, endH);
    const high = Math.max(startH, endH);
    const midHeights = heights.filter((h) => h > low + 8 && h < high - 8);
    assertCondition(
      midHeights.length >= 2,
      `[${theme}] 筛选「${tabName}」容器高度瞬缩/瞬跳 (${startH} → ${endH}，中间帧仅 ${midHeights.length})`,
    );
    assertCondition(
      Math.min(...heights) >= low - 2 && Math.max(...heights) <= high + 2,
      `[${theme}] 筛选「${tabName}」容器高度越界过冲 (${Math.min(...heights)} ~ ${Math.max(...heights)}，目标 ${low} ~ ${high})`,
    );
  }

  const names = await page.locator(".projectsCanvas .projectItems .projectCard .projectName").allTextContents();
  assertCondition(
    names.length === expectedNames.length && expectedNames.every((name) => names.includes(name)),
    `[${theme}] 「${tabName}」筛选结果错误，实际为 ${names.join("、")}`,
  );
}

export async function verifyProjectLayoutMotion(page, theme) {
  await page.locator(".sidebarNav").getByRole("tab", { name: "项目", exact: true }).click();
  await page.waitForSelector(".projectsCanvas .projectItems .projectCard", { timeout: 8000 });
  await page.waitForTimeout(350);
  const projectCount = await page.locator(".projectsCanvas .projectItems .projectCard").count();
  assertCondition(projectCount === 5, `[${theme}] 项目视图应有 5 个项目卡，实际为 ${projectCount}`);

  // Stamp first card DOM node to ensure grid <-> list preserves DOM without full teardown
  await page.locator(".projectsCanvas .projectItems .projectCard").first().evaluate((el) => {
    el.dataset.smokePreserved = "1";
  });

  for (const [targetName, mode] of [["列表视图", "list"], ["网格视图", "grid"]]) {
    await startFrameSampler(page);
    await page.locator(".projectTools").getByRole("tab", { name: targetName, exact: true }).click();
    const frames = await readFrameSampler(page, 560);
    assertCondition(frames.length > 10, `[${theme}] 切换${targetName}未采集到足够帧 (${frames.length})`);
    assertCardsFreeOfOverlapAndStretch(frames, theme, `切换${targetName}`, { checkOverflow: true });

    const isList = await page.locator(".projectsCanvas .projectItems").evaluate((el) => el.classList.contains("listView"));
    assertCondition(isList === (mode === "list"), `[${theme}] 未切换到预期的${mode === "list" ? "列表" : "网格"}视图`);
  }

  const domPreserved = await page.locator(".projectsCanvas .projectItems .projectCard").first().evaluate((el) => el.dataset.smokePreserved === "1");
  assertCondition(domPreserved, `[${theme}] 网格↔列表切换时销毁重建了卡片 DOM，未保留原节点`);

  const allNames = ["冒烟演示项目", "历史项目二", "历史项目三", "历史项目四", "历史项目五"];
  const ownedNames = ["冒烟演示项目", "历史项目二"];
  const sharedNames = ["历史项目三", "历史项目四", "历史项目五"];

  await assertOwnershipFilter(page, theme, "我拥有的", ownedNames, true);
  await assertOwnershipFilter(page, theme, "共享给我的", sharedNames, false);
  await assertOwnershipFilter(page, theme, "全部", allNames, true);

  // Rapid segmented control clicks: indicator must stay inside track bounds without wild overshoot
  await startFrameSampler(page);
  const scopeTabs = page.locator(".projectList .sectionHeader");
  for (const tabName of ["我拥有的", "共享给我的", "全部", "我拥有的", "全部"]) {
    await scopeTabs.getByRole("tab", { name: tabName, exact: true }).click();
    await page.waitForTimeout(55);
  }
  const rapidFrames = await readFrameSampler(page, 420);
  const validRapidFrames = rapidFrames.filter((frame) => frame.scopeTrack && frame.scopeIndicator);
  assertCondition(
    validRapidFrames.length > 10,
    `[${theme}] 归属筛选胶囊快速连续切换采样不足 (${validRapidFrames.length} 帧)`,
  );
  const indicatorXs = validRapidFrames.map((frame) => frame.scopeIndicator.x);
  assertCondition(
    Math.max(...indicatorXs) - Math.min(...indicatorXs) >= 40,
    `[${theme}] 归属筛选胶囊快速连续切换未观察到滑块位移 (${Math.min(...indicatorXs)} ~ ${Math.max(...indicatorXs)})`,
  );
  const indicatorOutOfTrack = validRapidFrames.filter((frame) => (
    frame.scopeIndicator.x < frame.scopeTrack.x - 0.5
    || frame.scopeIndicator.x + frame.scopeIndicator.w > frame.scopeTrack.x + frame.scopeTrack.w + 0.5
  ));
  assertCondition(
    indicatorOutOfTrack.length === 0,
    `[${theme}] 归属筛选胶囊快速连续切换时滑块越出轨道过冲 (${indicatorOutOfTrack.length} 帧)`,
  );

  await page.locator(".sidebarNav").getByRole("tab", { name: "首页", exact: true }).click();
  await page.waitForSelector(".homeCanvas", { timeout: 8000 });
  await page.waitForTimeout(300);
}

function assertCanvasWidthUnchanged(frames, theme, label) {
  const canvasWidths = frames.map((frame) => frame.canvas?.w).filter((w) => typeof w === "number");
  assertCondition(canvasWidths.length > 10, `[${theme}] ${label} 全出血画布宽度采样不足 (${canvasWidths.length})`);
  const spread = Math.max(...canvasWidths) - Math.min(...canvasWidths);
  assertCondition(
    spread <= 2,
    `[${theme}] ${label} 全出血画布宽度发生意外变化 (${Math.min(...canvasWidths)} ~ ${Math.max(...canvasWidths)}px，跨度 ${spread.toFixed(1)}px)`,
  );
}

function assertSmoothTopRightIsland(frames, theme, label, direction) {
  assertCondition(frames.length > 10, `[${theme}] ${label} 未采集到足够动画帧 (${frames.length})`);
  const samples = frames.filter((frame) => frame.islandTopRight);
  assertCondition(samples.length > 10, `[${theme}] ${label} 右上岛位置采样不足 (${samples.length})`);
  const startX = samples[0].islandTopRight.x;
  const endX = samples[samples.length - 1].islandTopRight.x;
  const delta = endX - startX;
  assertCondition(
    Math.abs(delta) >= 300 && Math.sign(delta) === direction,
    `[${theme}] ${label} 右上岛位移不符合预期 (${startX} → ${endX})`,
  );

  const transitionDuration = assertTransitionObserved(frames, "islandTopRightRightTransition", "right", theme, label, 300);

  let intermediateFrames = 0;
  let previousX = startX;
  let previousT = samples[0].t;
  for (const frame of samples) {
    const x = frame.islandTopRight.x;
    const isIntermediate = direction > 0 ? x > startX + 24 && x < endX - 24 : x < startX - 24 && x > endX + 24;
    if (isIntermediate) intermediateFrames += 1;
    const step = Math.abs(x - previousX);
    const elapsed = Math.max(0, frame.t - previousT);
    const curveLimit = 4.5 * (elapsed / transitionDuration) * Math.abs(delta) + 10;
    const allowedStep = Math.min(Math.abs(delta) * 0.45, curveLimit);
    assertCondition(
      step <= allowedStep,
      `[${theme}] ${label} 右上岛单帧位移 ${step.toFixed(1)}px 超出允许上限 ${allowedStep.toFixed(1)}px (${previousX}→${x} @${frame.t}ms, Δt=${elapsed.toFixed(1)}ms)`,
    );
    previousX = x;
    previousT = frame.t;
  }
  assertCondition(
    intermediateFrames >= 3,
    `[${theme}] ${label} 右上岛位移过渡缺少足够中间帧 (${startX} → ${endX}，仅 ${intermediateFrames} 帧)`,
  );
  return { startX, endX };
}

function assertPanelMorphStaysInBounds(frames, theme, label) {
  const panelFrames = frames.filter((frame) => frame.agent);
  assertCondition(panelFrames.length > 10, `[${theme}] ${label} Agent 面板采样不足`);
  for (const [prop, axisLabel] of [["y", "顶部"], ["x", "左侧"], ["w", "宽度"]]) {
    const values = panelFrames.map((frame) => frame.agent[prop]);
    const minTarget = Math.min(values[0], values[values.length - 1]);
    const maxTarget = Math.max(values[0], values[values.length - 1]);
    assertCondition(
      Math.min(...values) >= minTarget - 1 && Math.max(...values) <= maxTarget + 1,
      `[${theme}] ${label} Agent ${axisLabel}越界过冲 (${Math.min(...values)} ~ ${Math.max(...values)}，目标 ${minTarget} ~ ${maxTarget})`,
    );
  }

  const startH = panelFrames[0].agent.h;
  const endH = panelFrames[panelFrames.length - 1].agent.h;
  const lowH = Math.min(startH, endH);
  const highH = Math.max(startH, endH);
  const topRightSamples = frames.filter((frame) => frame.islandTopRight);
  const islandStartX = topRightSamples[0]?.islandTopRight.x;
  const islandEndX = topRightSamples.at(-1)?.islandTopRight.x;
  assertCondition(
    typeof islandStartX === "number" && typeof islandEndX === "number",
    `[${theme}] ${label} 未采集到右上岛起止位置`,
  );
  const islandLow = Math.min(islandStartX, islandEndX);
  const islandHigh = Math.max(islandStartX, islandEndX);
  const midHeightFrames = panelFrames.filter((frame) => frame.agent.h > lowH + 12 && frame.agent.h < highH - 12);
  assertCondition(midHeightFrames.length > 0, `[${theme}] ${label} Agent 高度未经历平滑过渡 (${startH} → ${endH})`);
  for (const frame of midHeightFrames) {
    const x = frame.islandTopRight?.x;
    assertCondition(
      x > islandLow + 12 && x < islandHigh - 12,
      `[${theme}] ${label} Agent 高度处于过渡中段时右上岛已到位 (${x}，目标区间 ${islandStartX} → ${islandEndX})`,
    );
  }
}

function assertNoHollowClose(frames, theme, label) {
  const hollowFrames = frames.filter((frame) => frame.agent && frame.agentOpacity > 0.15 && frame.agentInnerDisplay === "none");
  assertCondition(
    hollowFrames.length === 0,
    `[${theme}] ${label} 关闭对话时内容瞬间消失留下空框 (${hollowFrames.length} 帧)`,
  );
  const closedSample = frames.at(-1);
  assertCondition(
    !closedSample.agent || closedSample.agentOpacity <= 0.02,
    `[${theme}] ${label} 关闭对话后 Agent 面板仍可见 (opacity=${closedSample.agentOpacity})`,
  );
}

export async function verifyAgentMotion(page, theme) {
  // 1. 停靠态键盘调宽：Agent 实际变宽，全出血画布宽度不变，右上岛紧贴 Agent 左缘（间距恒为 14 ± 2.5px）
  const leftHandle = page.locator("#agentPanel .resizeHandle.left");
  await leftHandle.focus();
  const beforeAgentW = (await page.locator("#agentPanel").boundingBox())?.width ?? 0;
  await startFrameSampler(page);
  for (let i = 0; i < 3; i += 1) {
    await page.keyboard.press("ArrowLeft");
    await page.waitForTimeout(40);
  }
  const resizeFrames = await readFrameSampler(page, 260);
  const validResizeFrames = resizeFrames.filter((frame) => frame.agent && frame.islandTopRight);
  assertCondition(validResizeFrames.length > 10, `[${theme}] 停靠态键盘调宽采样不足 (${validResizeFrames.length} 帧)`);
  assertCanvasWidthUnchanged(resizeFrames, theme, "停靠态键盘调宽");
  const agentWidthDelta = validResizeFrames.at(-1).agent.w - beforeAgentW;
  assertCondition(
    agentWidthDelta >= 44,
    `[${theme}] 停靠态键盘调宽未实际生效 (Agent +${agentWidthDelta.toFixed(1)}px)`,
  );
  const resizeGaps = validResizeFrames
    .map((frame) => ({
      t: frame.t,
      gap: frame.agent.x - (frame.islandTopRight.x + frame.islandTopRight.w),
    }))
    .filter((entry) => Math.abs(entry.gap - 14) > 2.5);
  assertCondition(
    resizeGaps.length === 0,
    `[${theme}] 停靠态键盘调宽时右上岛与 Agent 间距偏离 14px (${resizeGaps.slice(0, 3).map((g) => `${g.t}ms:${g.gap.toFixed(1)}px`).join(", ")})`,
  );
  for (let i = 0; i < 3; i += 1) {
    await page.keyboard.press("ArrowRight");
  }
  await page.waitForTimeout(100);

  // 2. 停靠 → 悬浮
  await startFrameSampler(page);
  await page.locator("#agentPanel").getByRole("button", { name: "切换为悬浮" }).click();
  let frames = await readFrameSampler(page, 620);
  assertCanvasWidthUnchanged(frames, theme, "切换为悬浮");
  assertSmoothTopRightIsland(frames, theme, "切换为悬浮", 1);
  assertPanelMorphStaysInBounds(frames, theme, "切换为悬浮");
  assertCondition(Boolean(frames.at(-1)?.agentFloating), `[${theme}] 切换为悬浮后未绑定 .floating 类`);

  // 3. 悬浮 → 关闭 → 重开
  await startFrameSampler(page);
  await page.locator("#agentPanel").getByRole("button", { name: "关闭对话" }).click();
  frames = await readFrameSampler(page, 520);
  assertNoHollowClose(frames, theme, "悬浮态");

  await startFrameSampler(page);
  await page.getByRole("button", { name: "TakeOne Agent", exact: true }).click();
  frames = await readFrameSampler(page, 520);
  const floatingReopened = frames.at(-1);
  assertCondition(
    floatingReopened.agent && floatingReopened.agentOpacity >= 0.98 && floatingReopened.agentFloating,
    `[${theme}] 悬浮态重新打开后 Agent 面板未恢复可见或丢失 .floating 类 (opacity=${floatingReopened.agentOpacity}, floating=${floatingReopened.agentFloating})`,
  );
  await page.waitForTimeout(120);

  // 4. 悬浮 → 停靠
  await startFrameSampler(page);
  await page.locator("#agentPanel").getByRole("button", { name: "停靠到右侧" }).click();
  frames = await readFrameSampler(page, 620);
  assertCanvasWidthUnchanged(frames, theme, "停靠到右侧");
  assertSmoothTopRightIsland(frames, theme, "停靠到右侧", -1);
  assertPanelMorphStaysInBounds(frames, theme, "停靠到右侧");
  assertCondition(!frames.at(-1)?.agentFloating, `[${theme}] 停靠到右侧后仍保留 .floating 类`);

  // 5. 停靠 → 关闭
  await startFrameSampler(page);
  await page.locator("#agentPanel").getByRole("button", { name: "关闭对话" }).click();
  frames = await readFrameSampler(page, 620);
  assertCanvasWidthUnchanged(frames, theme, "关闭对话");
  assertSmoothTopRightIsland(frames, theme, "关闭对话", 1);
  assertNoHollowClose(frames, theme, "停靠态");

  // 6. 关闭 → 停靠（重开）
  await startFrameSampler(page);
  await page.getByRole("button", { name: "TakeOne Agent", exact: true }).click();
  frames = await readFrameSampler(page, 650);
  assertCanvasWidthUnchanged(frames, theme, "重新打开 Agent");
  assertSmoothTopRightIsland(frames, theme, "重新打开 Agent", -1);
  const reopenedSample = frames.at(-1);
  assertCondition(
    reopenedSample.agent && reopenedSample.agentOpacity >= 0.98 && reopenedSample.islandTopRight,
    `[${theme}] 重新打开后 Agent 面板未恢复可见 (opacity=${reopenedSample.agentOpacity})`,
  );
  const finalGap = reopenedSample.agent.x - (reopenedSample.islandTopRight.x + reopenedSample.islandTopRight.w);
  assertCondition(
    Math.abs(finalGap - 14) <= 2.5,
    `[${theme}] 重新打开后右上岛与 Agent 间距偏离 14px (${finalGap.toFixed(1)}px)`,
  );
  await page.waitForTimeout(240);
}
