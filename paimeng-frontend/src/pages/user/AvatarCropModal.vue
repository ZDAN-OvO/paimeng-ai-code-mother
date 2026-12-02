<template>
  <a-modal
    open
    title="裁剪头像"
    width="min(440px, calc(100% - 24px))"
    :get-container="false"
    :mask-closable="false"
    :focus-trigger-after-close="false"
    :style="{ top: 'min(8vh, 56px)' }"
    @cancel="$emit('cancel')"
  >
    <div v-if="image" class="crop-editor">
      <div class="crop-frame" :class="{ 'is-dragging': drag }">
        <canvas
          ref="canvas"
          :width="outputSize"
          :height="outputSize"
          tabindex="0"
          aria-label="头像裁剪预览，使用方向键移动图片"
          @pointerdown="startDrag"
          @pointermove="moveDrag"
          @pointerup="endDrag"
          @pointercancel="endDrag"
          @lostpointercapture="endDrag"
          @keydown="moveWithKeyboard"
        />
        <div class="crop-guides" aria-hidden="true"></div>
      </div>
      <p class="crop-hint">拖动图片调整位置，滑动下方控件调整大小。</p>
      <label class="crop-zoom">
        缩放
        <input
          type="range"
          min="1"
          max="4"
          step="0.01"
          :value="zoom"
          :aria-valuetext="Math.round(zoom * 100) + '%'"
          @input="changeZoom"
        />
      </label>
    </div>
    <p v-else-if="!error" class="crop-hint" role="status">正在读取图片…</p>
    <p v-if="error" class="paimeng-form-error" role="alert">{{ error }}</p>
    <template #footer>
      <a-button class="paimeng-button-secondary" @click="$emit('cancel')">取消</a-button>
      <a-button
        class="paimeng-button-primary"
        type="primary"
        :disabled="!rendered"
        :loading="exporting"
        @click="confirmCrop"
      >
        确认裁剪
      </a-button>
    </template>
  </a-modal>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watchEffect } from 'vue'
import { getAvatarCrop } from '@/utils/avatarCrop'

const props = defineProps<{ source: File }>()
const emit = defineEmits<{ cancel: []; confirm: [file: File] }>()

const outputSize = 512
const image = shallowRef<HTMLImageElement>()
const canvas = ref<HTMLCanvasElement>()
const zoom = ref(1)
const center = ref({ x: 0, y: 0 })
const error = ref('')
const rendered = ref(false)
const exporting = ref(false)
const drag = ref<{ id: number; x: number; y: number }>()
let sourceUrl = ''
let active = true

const crop = computed(() =>
  image.value
    ? getAvatarCrop(image.value.naturalWidth, image.value.naturalHeight, zoom.value, center.value)
    : undefined,
)

onMounted(async () => {
  try {
    sourceUrl = URL.createObjectURL(props.source)
    const decoded = new Image()
    decoded.src = sourceUrl
    await decoded.decode()
    if (!active) return
    const { naturalWidth, naturalHeight } = decoded
    if (!naturalWidth || !naturalHeight) throw new Error()
    center.value = { x: naturalWidth / 2, y: naturalHeight / 2 }
    image.value = decoded
  } catch {
    if (active) error.value = '无法读取图片，请重新选择一张 JPG、PNG 或 WebP 图片'
  }
})

onBeforeUnmount(() => {
  active = false
  if (sourceUrl) URL.revokeObjectURL(sourceUrl)
})

watchEffect(
  () => {
    if (!canvas.value || !image.value || !crop.value) return
    const context = canvas.value.getContext('2d')
    if (!context) {
      error.value = '无法预览图片，请重试'
      return
    }
    const { x, y, size } = crop.value
    context.clearRect(0, 0, outputSize, outputSize)
    context.drawImage(image.value, x, y, size, size, 0, 0, outputSize, outputSize)
    rendered.value = true
  },
  { flush: 'post' },
)

function startDrag(event: PointerEvent) {
  if (event.button !== 0 || drag.value) return
  const surface = event.currentTarget as HTMLCanvasElement
  surface.focus()
  surface.setPointerCapture(event.pointerId)
  drag.value = { id: event.pointerId, x: event.clientX, y: event.clientY }
}

function moveDrag(event: PointerEvent) {
  if (!drag.value || drag.value.id !== event.pointerId) return
  moveImage(event.clientX - drag.value.x, event.clientY - drag.value.y)
  drag.value = { id: event.pointerId, x: event.clientX, y: event.clientY }
}

function endDrag(event: PointerEvent) {
  if (drag.value?.id === event.pointerId) drag.value = undefined
}

function moveImage(dx: number, dy: number) {
  if (!crop.value || !canvas.value) return
  const width = canvas.value.getBoundingClientRect().width
  if (!width) return
  const { x, y, size } = crop.value
  const scale = size / width
  center.value = { x: x + size / 2 - dx * scale, y: y + size / 2 - dy * scale }
  keepVisibleCenter()
}

function moveWithKeyboard(event: KeyboardEvent) {
  const step = 12
  switch (event.key) {
    case 'ArrowUp':
      moveImage(0, -step)
      break
    case 'ArrowDown':
      moveImage(0, step)
      break
    case 'ArrowLeft':
      moveImage(-step, 0)
      break
    case 'ArrowRight':
      moveImage(step, 0)
      break
    default:
      return
  }
  event.preventDefault()
}

function changeZoom(event: Event) {
  zoom.value = Number((event.currentTarget as HTMLInputElement).value)
  keepVisibleCenter()
}

function keepVisibleCenter() {
  if (!crop.value) return
  const { x, y, size } = crop.value
  center.value = { x: x + size / 2, y: y + size / 2 }
}

async function confirmCrop() {
  const surface = canvas.value
  if (!surface || !rendered.value || exporting.value) return
  exporting.value = true
  error.value = ''
  try {
    const blob = await new Promise<Blob | null>((resolve) => surface.toBlob(resolve, 'image/png'))
    if (!active) return
    if (!blob) throw new Error()
    emit('confirm', new File([blob], 'avatar.png', { type: blob.type }))
  } catch {
    if (active) error.value = '无法生成头像，请重试'
  } finally {
    if (active) exporting.value = false
  }
}
</script>

<style scoped>
.crop-editor {
  max-width: 320px;
  margin-inline: auto;
}

.crop-frame {
  position: relative;
}

.crop-frame canvas {
  display: block;
  width: 100%;
  height: auto;
  touch-action: none;
  cursor: grab;
  background: var(--slot);
}

.crop-frame.is-dragging canvas {
  cursor: grabbing;
}

.crop-guides {
  position: absolute;
  inset: 0;
  border: 1px solid #fff;
  pointer-events: none;
  background:
    linear-gradient(90deg, #ffffffa8 1px, transparent 1px) 50% 0 / 33.333% 100%,
    linear-gradient(180deg, #ffffffa8 1px, transparent 1px) 0 50% / 100% 33.333%;
  box-shadow: inset 0 0 0 1px #18181b40;
}

.crop-hint {
  margin: 12px 0 0;
  color: var(--muted);
  font-size: 13px;
}

.crop-zoom {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 6px;
  font-weight: 600;
}

.crop-zoom input {
  flex: 1;
  min-width: 0;
  height: 36px;
  accent-color: var(--orange-ink);
}
</style>
