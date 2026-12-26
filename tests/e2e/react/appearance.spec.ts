import { test, expect } from "@playwright/test";
import { configuredMember } from "./account";

for (const [width, height] of [[1280, 720], [1600, 960], [2560, 1440]]) {
  test("外观和键盘操作 " + width, async ({ page }) => {
    await page.setViewportSize({ width, height });
    await page.emulateMedia({ colorScheme: "light" });
    await configuredMember(page, "appearance_" + width);
    await page.goto("/#/home");
    const settings = page.getByRole("button", { name: "设置", exact: true });
    const unfocused = await settings.evaluate(element => getComputedStyle(element).boxShadow);
    await page.emulateMedia({ reducedMotion: "reduce" });
    await expect(settings).toHaveCSS("transition-duration", "0s");
    await page.emulateMedia({ reducedMotion: "no-preference" });
    await settings.focus();
    await page.keyboard.press("Tab");
    await page.keyboard.press("Shift+Tab");
    await expect(settings).toBeFocused();
    await expect(settings).not.toHaveCSS("box-shadow", unfocused);
    await page.keyboard.press("Enter");
    const dialog = page.getByRole("dialog", { name: "设置" });
    await expect(dialog).toBeInViewport({ ratio: 1 });
    await page.screenshot({ path: ".tmp/react/dark-" + width + ".png", animations: "disabled" });
    await expect(dialog.getByText("系统管理")).toHaveCount(0);
    const body = page.locator("body");
    await expect(body).toHaveCSS("background-color", "rgb(13, 13, 13)");
    await expect(dialog.getByRole("radio", { name: "深色" })).toBeChecked();
    await dialog.getByText("浅色", { exact: true }).click();
    await expect(body).toHaveCSS("color-scheme", "light");
    await page.screenshot({ path: ".tmp/react/light-" + width + ".png", animations: "disabled" });
    await page.emulateMedia({ colorScheme: "dark" });
    await expect(body).toHaveCSS("color-scheme", "light");
    await dialog.getByText("跟随系统", { exact: true }).click();
    await expect(body).toHaveCSS("color-scheme", "dark");
    await page.emulateMedia({ colorScheme: "light" });
    await expect(body).toHaveCSS("color-scheme", "light");
    await dialog.getByText("减少动态效果", { exact: true }).click();
    await expect(dialog.getByRole("switch")).toBeChecked();
    await page.keyboard.press("Escape");
    await expect(settings).toBeFocused();
    await expect(settings).toHaveCSS("transition-duration", "0s");
    await page.reload();
    await expect(body).toHaveCSS("color-scheme", "light");
    await settings.click();
    await expect(dialog.getByRole("switch")).toBeChecked();
    await expect(dialog.getByRole("radio", { name: "跟随系统" })).toBeChecked();
  });
}
