<script setup lang="ts">
import { CloseOutlined, ReloadOutlined } from '@ant-design/icons-vue'
import { MAX_IMAGES, type DraftImage } from '@/composables/useImageAttachments'

defineProps<{ images: DraftImage[]; disabled?: boolean }>()
defineEmits<{ remove: [key: number]; retry: [key: number] }>()
</script>

<template>
  <div v-if="images.length" class="image-attachments" aria-label="待发送图片">
    <div class="attachment-count" role="status">{{ images.length }}/{{ MAX_IMAGES }}</div>
    <ul class="attachment-strip" aria-label="已选图片" tabindex="0">
      <li v-for="(image, index) in images" :key="image.key" class="attachment-tile">
        <img
          :src="image.previewUrl"
          :alt="image.file.name || '图片 ' + (index + 1)"
          loading="lazy"
        />
        <div
          v-if="image.status !== 'ready'"
          class="attachment-status"
          :class="{ 'upload-error': image.status === 'error' }"
          :title="image.error"
          role="status"
        >
          {{ image.status === 'error' ? '上传失败' : '上传中' }}
        </div>
        <button
          v-if="image.status === 'error'"
          type="button"
          class="attachment-retry"
          :disabled="disabled"
          :aria-label="'重试上传图片 ' + (index + 1)"
          :title="image.error || '重试上传'"
          @click="$emit('retry', image.key)"
        >
          <ReloadOutlined aria-hidden="true" />
        </button>
        <button
          type="button"
          class="attachment-remove"
          :disabled="disabled"
          :aria-label="'移除图片 ' + (index + 1)"
          @click="$emit('remove', image.key)"
        >
          <CloseOutlined aria-hidden="true" />
        </button>
      </li>
    </ul>
  </div>
</template>

<style scoped>
.image-attachments {
  margin-bottom: 8px;
}
.attachment-count {
  margin-bottom: 3px;
  color: var(--muted);
  font-size: 11px;
}
.attachment-strip {
  display: grid;
  grid-template-columns: repeat(auto-fill, 54px);
  gap: 7px;
  max-height: 119px;
  overflow: auto;
  padding: 2px;
  margin: 0;
  list-style: none;
  scrollbar-width: thin;
}
.attachment-tile {
  position: relative;
  width: 54px;
  height: 54px;
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--slot);
}
.attachment-tile img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.attachment-status {
  position: absolute;
  right: 0;
  bottom: 0;
  left: 0;
  padding: 1px 0;
  color: white;
  background: #18181bc9;
  text-align: center;
  font-size: 10px;
}
.attachment-status.upload-error {
  background: #8c3229;
}
.attachment-remove,
.attachment-retry {
  position: absolute;
  top: 1px;
  display: grid;
  width: 22px;
  height: 22px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 5px;
  background: #fffc;
  color: var(--ink);
  cursor: pointer;
  font-size: 10px;
}
.attachment-remove {
  right: 1px;
}
.attachment-retry {
  left: 1px;
}
.attachment-remove:focus-visible,
.attachment-retry:focus-visible {
  outline-offset: -2px;
}
</style>
