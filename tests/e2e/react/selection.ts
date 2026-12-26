import { expect, type Page } from "@playwright/test";

export function selection(page: Page, name: string) {
  return page.getByRole("button", { name }).and(page.locator('[aria-haspopup="listbox"]'));
}

export async function chooseOption(page: Page, name: string, label: string | RegExp) {
  await selection(page, name).click();
  await page.getByRole("option", { name: label, exact: typeof label === "string" }).click();
}

export async function expectChoiceCount(page: Page, name: string, count: number) {
  await selection(page, name).click();
  await expect(page.getByRole("option")).toHaveCount(count);
  await page.getByRole("option", { selected: true }).press("Escape");
  await expect(selection(page, name)).toHaveAttribute("aria-expanded", "false");
}
