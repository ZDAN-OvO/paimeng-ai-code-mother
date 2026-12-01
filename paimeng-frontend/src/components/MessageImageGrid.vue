<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { Image as AntImage, message } from 'ant-design-vue'
import { PictureOutlined } from '@ant-design/icons-vue'
import { fetchAttachment, loadAttachmentThumbnail } from '@/utils/attachmentPreview'

const props = withDefaults(
  defineProps<{ attachments: API.ChatImageAttachment[]; allowImageRequests?: boolean }>(),
  { allowImageRequests: true },
)
const grid = ref<HTMLElement>()
const thumbnails = ref<Record<string, string>>({})
const errors = ref(new Set<string>())
const originalUrl = ref('')
const loadingOriginal = ref(false)
let observer: IntersectionObserver | undefined
let thumbnailsController: AbortController | undefined
let originalController: AbortController | undefined
let trigger: HTMLElement | undefined

function closePreview(restoreFocus = true) {
  originalController?.abort()
  originalController = undefined
  if (originalUrl.value) URL.revokeObjectURL(originalUrl.value)
  originalUrl.value = ''
  loadingOriginal.value = false
  if (restoreFocus) trigger?.focus()
  trigger = undefined
}

async function openPreview(image: API.ChatImageAttachment, event: MouseEvent) {
  if (!props.allowImageRequests) return
  closePreview(false)
  trigger = event.currentTarget as HTMLElement
  const controller = new AbortController()
  originalController = controller
  loadingOriginal.value = true
  try {
    const blob = await fetchAttachment(image.url, controller.signal)
    if (!controller.signal.aborted) originalUrl.value = URL.createObjectURL(blob)
  } catch {
    if (!controller.signal.aborted) message.error('无法打开图片，请重试')
  } finally {
    if (!controller.signal.aborted) loadingOriginal.value = false
  }
}

async function loadThumbnail(image: API.ChatImageAttachment, signal: AbortSignal) {
  try {
    const blob = await loadAttachmentThumbnail(image, signal)
    if (blob && !signal.aborted) thumbnails.value[image.id] = URL.createObjectURL(blob)
  } catch {
    if (!signal.aborted) errors.value.add(image.id)
  }
}

function resetImages() {
  observer?.disconnect()
  thumbnailsController?.abort()
  for (const url of Object.values(thumbnails.value)) URL.revokeObjectURL(url)
  thumbnails.value = {}
  errors.value.clear()
  closePreview(false)
}

function observeImages() {
  resetImages()
  if (!props.allowImageRequests) return
  const controller = new AbortController()
  thumbnailsController = controller
  const targets = grid.value?.querySelectorAll<HTMLElement>('[data-chat-image]')
  if (!targets) return
  const images = new Map(props.attachments.map((image) => [image.id, image]))
  const load = (target: HTMLElement) => {
    const image = images.get(target.dataset.chatImage ?? '')
    if (image) void loadThumbnail(image, controller.signal)
  }
  if (typeof IntersectionObserver === 'undefined') {
    targets.forEach(load)
    return
  }
  observer = new IntersectionObserver((entries, source) => {
    for (const entry of entries) {
      if (!entry.isIntersecting) continue
      source.unobserve(entry.target)
      load(entry.target as HTMLElement)
    }
  })
  targets.forEach((target) => observer?.observe(target))
}

onMounted(observeImages)
watch(() => [props.attachments, props.allowImageRequests], observeImages, { flush: 'post' })
onUnmounted(resetImages)

function onPreviewVisibility(visible: boolean) {
  if (!visible) void nextTick(() => closePreview())
}
</script>

<template>
  <div ref="grid" class="message-image-grid" aria-label="消息图片">
    <template v-if="allowImageRequests">
      <button
        v-for="(image, index) in attachments"
        :key="image.id"
        class="message-image"
        type="button"
        :data-chat-image="image.id"
        :aria-label="'查看大图 ' + (index + 1)"
        :title="errors.has(image.id) ? '缩略图加载失败，点击查看原图' : undefined"
        @click="openPreview(image, $event)"
      >
        <img v-if="thumbnails[image.id]" :src="thumbnails[image.id]" alt="" loading="lazy" />
        <PictureOutlined v-else aria-hidden="true" />
      </button>
      <span v-if="loadingOriginal" class="image-loading" role="status">正在读取图片…</span>
      <AntImage.PreviewGroup
        v-if="originalUrl"
        :preview="{ visible: true, onVisibleChange: onPreviewVisibility }"
      >
        <AntImage :src="originalUrl" alt="消息原图" style="display: none" />
      </AntImage.PreviewGroup>
    </template>
    <template v-else>
      <span
        v-for="image in attachments"
        :key="image.id"
        class="message-image image-unavailable"
        role="img"
        aria-label="附件仅上传者可查看"
        title="附件仅上传者可查看"
      >
        <PictureOutlined aria-hidden="true" />
      </span>
    </template>
  </div>
</template>

<style scoped>
.message-image-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  width: min(222px, 100%);
}
.message-image {
  display: grid;
  width: 68px;
  height: 68px;
  place-items: center;
  overflow: hidden;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--slot);
  color: var(--muted);
  cursor: zoom-in;
}
.image-unavailable {
  cursor: default;
}
.message-image img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.image-loading {
  flex-basis: 100%;
  color: var(--muted);
  font-size: 11px;
}
</style>
