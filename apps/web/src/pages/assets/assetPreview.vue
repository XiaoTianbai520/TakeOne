<template>
  <span ref="preview" class="assetPreview">
    <icon-photo-off v-if="failed" :size="24" />
    <svg v-else-if="item.mediaType === 'audio'" class="wave" viewBox="0 0 256 100" aria-label="音频" role="img">
      <rect v-for="(height, i) in wave" :key="i" :x="i * 4" :y="50 - height / 2" :height="height" width="2.4" rx="1.2" />
    </svg>
    <img v-else-if="item.mediaType === 'image'" :src="assetsApi.thumbnailUrl(item.id)" alt="" loading="lazy" draggable="false" @error="failed = true" />
    <img v-else-if="inView && !videoFallback" :src="assetsApi.thumbnailUrl(item.id)" alt="" draggable="false" @error="videoFallback = true" />
    <video v-else-if="inView" muted playsinline preload="metadata" :src="assetsApi.contentUrl(item.id) + '#t=0.01'" @error="failed = true" />
    <span v-if="item.mediaType !== 'image' && !compact" class="duration">
      <icon-music v-if="item.mediaType === 'audio'" :size="13" /><icon-player-play-filled v-else :size="12" />{{ duration(item.durationMs) }}
    </span>
  </span>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from "vue";
import { IconMusic, IconPhotoOff, IconPlayerPlayFilled } from "@tabler/icons-vue";
import { assetsApi, type AssetItemVO } from "@/lib/assetsApi";
import { duration } from "./assetDisplay";

const props = defineProps<{ item: AssetItemVO; compact?: boolean }>();
const preview = ref<HTMLElement>();
const failed = ref(false);
const videoFallback = ref(false);
const inView = ref(false);
let observer: IntersectionObserver | undefined;
const wave = Array.from({ length: 64 }, (_, i) => 4 + 68 * Math.abs(Math.sin(i * .18) * Math.cos(i * 1.74)));

// M1 缩略图接口可能回退到原视频流，进入视区再请求首帧。
onMounted(() => {
  if (props.item.mediaType !== "video" || !preview.value) return;
  observer = new IntersectionObserver(entries => {
    if (!entries.some(entry => entry.isIntersecting)) return;
    inView.value = true;
    observer?.disconnect();
  });
  observer.observe(preview.value);
});
onBeforeUnmount(() => observer?.disconnect());
</script>

<style scoped lang="scss">
.assetPreview {
  position: relative;
  display: grid;
  place-items: center;
  overflow: hidden;
  width: 100%;
  aspect-ratio: 16/9;
  background: var(--tf-inset);
  color: var(--tf-text-2);
  img, video, .wave { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; }
  .wave {
    fill: var(--tf-type-audio);
    background: radial-gradient(ellipse, color-mix(in srgb, var(--tf-type-audio) 14%, transparent), transparent);
  }
  .duration {
    position: absolute;
    display: flex;
    align-items: center;
    gap: 4px;
    bottom: 8px;
    right: 8px;
    font-size: 11.5px;
    padding: 4px 7px;
    border-radius: 6px;
    background: rgba(4, 6, 10, .76);
    color: white;
  }
}
</style>
