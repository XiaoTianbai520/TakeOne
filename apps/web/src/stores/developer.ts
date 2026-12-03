import { defineStore } from "pinia";
import { accountStorage } from "@/lib/accountStorage";

export const useDeveloperStore = defineStore("developer", {
  state: () => ({ developerConfirmed: false }),
  persist: { key: "toonflow.developer", storage: accountStorage },
});
