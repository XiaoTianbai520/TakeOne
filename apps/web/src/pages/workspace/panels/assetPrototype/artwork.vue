<template>
  <div class="artwork">
    <div v-if="item.type === '文本'" class="scriptText">{{ item.text }}</div>
    <video v-else-if="item.type === '视频'" :src="item.url" :controls="play" preload="metadata" />
    <audio v-else-if="item.type === '音频' && play" :src="item.url" controls />
    <icon-wave-sine v-else-if="item.type === '音频'" :size="52" />
    <img v-else-if="item.url" :src="item.url" draggable="false" alt="">
    <span v-else class="still" :style="{ backgroundPosition: (0.45 + n % 4 * 33.03) + '% ' + (0.45 + Math.floor(n / 4) * 33.03) + '%' }" />
    <slot />
  </div>
</template>

<script setup lang="ts">
import { computed } from "vue";
import { IconWaveSine } from "@tabler/icons-vue";
import type { Material } from "./samples";
const props = defineProps<{ item: Material; play?: boolean }>();
const n = computed(() => props.item.pic ?? 0);
</script>

<style scoped lang="scss">
.artwork {
  position: relative; display: grid; place-items: center; overflow: hidden; aspect-ratio: 1.3; border-radius: var(--tf-r-control);
  background: var(--tf-glass-inset);
  .still { position: absolute; width: 100%; aspect-ratio: 1; background: url("../../../../../../../docs/design/assetLibraryPrototype.png") no-repeat; background-size: 407%; }
  img,video,.scriptText { position: absolute; width: 100%; height: 100%; object-fit: cover; }
  audio { width: 100%; }
  .scriptText { padding: 12px; font-size: 13px; color: var(--tf-text-2); line-height: 1.8; overflow-wrap: anywhere; }
}
</style>
