<template>
  <div class="workspaceMenu">
    <div class="menuContent">
      <el-button class="toolButton" text aria-label="成员与设置" title="成员与设置" @click="membersVisible = true">
        <icon-users :size="17" aria-hidden="true" />
      </el-button>
      <el-button class="toolButton" text aria-label="设置" title="设置" @click="emit('openSettings')">
        <icon-settings :size="17" aria-hidden="true" />
      </el-button>
      <el-button class="toolButton" text aria-label="使用手册" title="使用手册" @click="emit('openManual')">
        <icon-help :size="17" aria-hidden="true" />
      </el-button>
      <accountMenu compact @logout="leaveAfterLogout" @openAdmin="emit('openAdmin')" />
    </div>
    <projectMembers v-model="membersVisible" :project="project" @leave="onLeft" @changed="onChanged" />
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { useRouter } from "vue-router";
import { IconHelp, IconSettings, IconUsers } from "@tabler/icons-vue";
import accountMenu from "@/components/accountMenu.vue";
import projectMembers from "@/pages/home/projectMembers.vue";
import { useWorkspaceStore } from "@/stores/workspace";

const emit = defineEmits<{ openSettings: []; openAdmin: []; openManual: [] }>();
const router = useRouter();
const workspaceStore = useWorkspaceStore();
const membersVisible = ref(false);
const project = computed(() => workspaceStore.project);

async function onLeft() {
  await router.replace("/home");
}

async function onChanged() {
  await workspaceStore.loadProjects().catch(() => undefined);
}

function leaveAfterLogout() {
  workspaceStore.reset();
  void router.replace("/login");
}
</script>

<style scoped lang="scss">
.workspaceMenu {
  .menuContent {
    display: flex;
    flex-direction: row;
    align-items: center;
    gap: 2px;

    .toolButton {
      width: 30px;
      height: 30px;
      margin: 0;
      padding: 0;
      border: 1px solid transparent;
      border-radius: var(--tf-r-chip);
      color: var(--tf-text-2);
      transition:
        transform var(--tf-dur-spring) var(--tf-ease-bouncy),
        background-color var(--tf-dur-fast) ease,
        border-color var(--tf-dur-fast) ease,
        color var(--tf-dur-fast) ease;

      &:hover {
        border-color: var(--tf-line-soft);
        background: var(--tf-glass-pill-active);
        color: var(--tf-text);
        transform: scale(1.06);
      }

      &:active {
        transform: scale(0.93);
        transition-duration: 90ms;
      }
    }
  }
}

@media (prefers-reduced-motion: reduce) {
  .workspaceMenu .toolButton {
    transition: none;
    transform: none;
  }
}
</style>
