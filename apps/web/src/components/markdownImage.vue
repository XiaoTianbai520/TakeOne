<template>
  <component v-if="allowed" :is="COMPONENT_RENDERERS.image" v-bind="image" />
  <component v-else-if="!image.node.loading" :is="UI.ErrorComponent" variant="image" message="图片不可用" />
</template>

<script setup lang="ts">
import { computed } from "vue";
import { COMPONENT_RENDERERS, UI, type ImageNodeRendererProps } from "vue-stream-markdown";

const { image } = defineProps<{ image: ImageNodeRendererProps }>();
const allowed = computed(() => /^https?:\/\//i.test(image.node.url)
  || /^\/api\/assets\/[a-f\d-]{36}\/(?:content|thumbnail)$/i.test(image.node.url));
</script>
