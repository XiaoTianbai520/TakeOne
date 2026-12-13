<template>
  <span ref="element" class="mentionThumbnail" aria-hidden="true">
    <img v-if="previewUrl && !failed" :src="previewUrl" alt="" draggable="false" @error="failed = true" />
    <slot v-else />
  </span>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { assetsApi } from "@/lib/assetsApi";

const props = defineProps<{ thumbnail?: { assetId: string; mimeType: string } }>();
const element = ref<HTMLElement>();
const inView = ref(false);
const previewUrl = computed(() => inView.value && props.thumbnail ? assetsApi.thumbnailUrl(props.thumbnail.assetId) : "");
const failed = ref(false);
let observer: IntersectionObserver | undefined;

onMounted(() => {
  observer = new IntersectionObserver(([entry]) => { inView.value = !!entry?.isIntersecting; });
  if (element.value) observer.observe(element.value);
});
onBeforeUnmount(() => observer?.disconnect());

watch(previewUrl, () => { failed.value = false; });
</script>

<style scoped lang="scss">
.mentionThumbnail {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 36px;
  height: 36px;
  overflow: hidden;
  border-radius: 5px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-secondary);

  img, video { width: 100%; height: 100%; object-fit: cover; pointer-events: none; }
}
</style>
