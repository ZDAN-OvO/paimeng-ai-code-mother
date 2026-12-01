<script setup lang="ts">
withDefaults(defineProps<{ viewport?: 'desktop' | 'phone' }>(), { viewport: 'desktop' })
</script>

<template>
  <div class="workspace-preview">
    <slot name="toolbar" />
    <div class="preview-stage" :class="{ 'phone-preview': viewport === 'phone' }">
      <div class="preview-canvas">
        <slot />
      </div>
    </div>
  </div>
</template>

<style scoped>
.workspace-preview {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  background: var(--stage, #f0eeea);
}
.preview-stage {
  display: flex;
  flex: 1;
  min-height: 0;
  justify-content: center;
  padding: var(--preview-stage-padding, 17px);
}
.preview-canvas {
  position: relative;
  width: 100%;
  min-width: 0;
  overflow: hidden;
  border: 1px solid var(--line, #e7e5e0);
  border-radius: 10px;
  background: var(--white, #fff);
}
.phone-preview .preview-canvas {
  max-width: 390px;
}
.preview-canvas :slotted(iframe) {
  display: block;
  width: calc(100% / var(--preview-scale, 1));
  height: calc(100% / var(--preview-scale, 1));
  border: 0;
  transform: scale(var(--preview-scale, 1));
  transform-origin: top left;
}
</style>
