import { computed, onScopeDispose, reactive, ref } from 'vue'
import { uploadChatImage } from '@/api/appTaskController'

export const MAX_IMAGES = 20
const MAX_IMAGE_BYTES = 5 * 1024 * 1024
const IMAGE_TYPES = ['image/png', 'image/jpeg', 'image/webp', 'image/gif']
export const IMAGE_ACCEPT = IMAGE_TYPES.join(',')
const UPLOAD_CONCURRENCY = 3

export interface DraftImage {
  key: number
  file: File
  previewUrl: string
  status: 'uploading' | 'ready' | 'error'
  attachment?: API.ChatImageAttachment
  error?: string
}

type ReadyDraftImage = Pick<DraftImage, 'key' | 'file'> & { attachment: API.ChatImageAttachment }

export function readAttachment(value: unknown): API.ChatImageAttachment | undefined {
  if (!value || typeof value !== 'object') return
  const { id, url, mimeType, sizeBytes, width, height } = value as API.ChatImageAttachment
  if (
    typeof id !== 'string' ||
    !/^[1-9]\d*$/.test(id) ||
    url !== '/api/app/chat/images/' + id + '/content' ||
    !IMAGE_TYPES.includes(mimeType) ||
    ![sizeBytes, width, height].every((n) => Number.isSafeInteger(n) && n > 0)
  ) {
    return
  }
  return { id, url, mimeType, sizeBytes, width, height }
}

export function sameImageOrder(a: readonly string[], b: readonly string[]) {
  return a.length === b.length && a.every((id, index) => id === b[index])
}

export function useImageAttachments(notify: (text: string) => void) {
  const images = ref<DraftImage[]>([])
  const uploads = new Map<number, AbortController>()
  let nextKey = 0

  const readyAttachments = computed(() =>
    images.value.flatMap(({ attachment }) => (attachment ? [attachment] : [])),
  )
  const readyImageIds = computed(() => readyAttachments.value.map(({ id }) => id))
  const hasUploading = computed(() => images.value.some(({ status }) => status === 'uploading'))
  const hasError = computed(() => images.value.some(({ status }) => status === 'error'))

  function startUploads() {
    for (const image of images.value) {
      if (uploads.size >= UPLOAD_CONCURRENCY) return
      if (image.status !== 'uploading' || uploads.has(image.key)) continue
      const controller = new AbortController()
      uploads.set(image.key, controller)
      void upload(image, controller)
    }
  }

  async function upload(image: DraftImage, controller: AbortController) {
    try {
      const { data } = await uploadChatImage(image.file, controller.signal)
      if (controller.signal.aborted) return
      const attachment = readAttachment(data.data)
      if (data.code !== 0 || !attachment) throw new Error(data.message || '图片上传失败')
      image.attachment = attachment
      image.status = 'ready'
    } catch (error) {
      if (!controller.signal.aborted) {
        image.status = 'error'
        image.error = error instanceof Error ? error.message : '图片上传失败'
      }
    } finally {
      uploads.delete(image.key)
      startUploads()
    }
  }

  function addFiles(files: Iterable<File>) {
    const warnings = new Set<string>()
    for (const file of files) {
      if (!IMAGE_TYPES.includes(file.type)) {
        warnings.add('请选择 PNG、JPEG、WebP 或 GIF 图片')
      } else if (file.size > MAX_IMAGE_BYTES) {
        warnings.add('单张图片不能超过 5MB')
      } else if (!file.size) {
        warnings.add('无法上传空图片')
      } else if (images.value.length >= MAX_IMAGES) {
        warnings.add('每条消息最多添加 20 张图片')
      } else {
        images.value.push(
          reactive({
            key: ++nextKey,
            file,
            previewUrl: URL.createObjectURL(file),
            status: 'uploading',
          }),
        )
      }
    }
    if (warnings.size) notify([...warnings].join('。'))
    startUploads()
  }

  function paste(event: ClipboardEvent, allowed = true) {
    const files = Array.from(event.clipboardData?.files ?? [])
    if (!files.length) return
    // 混合剪贴板也保留文本的默认粘贴行为。
    if (!event.clipboardData?.getData('text/plain')) event.preventDefault()
    if (allowed) addFiles(files)
  }

  function retry(key: number) {
    const image = images.value.find((item) => item.key === key)
    if (!image || image.status !== 'error') return
    image.status = 'uploading'
    image.error = undefined
    startUploads()
  }

  function remove(key: number) {
    const index = images.value.findIndex((image) => image.key === key)
    if (index < 0) return
    const [image] = images.value.splice(index, 1)
    uploads.get(key)?.abort()
    URL.revokeObjectURL(image!.previewUrl)
  }

  function clear() {
    for (const image of images.value) {
      uploads.get(image.key)?.abort()
      URL.revokeObjectURL(image.previewUrl)
    }
    images.value = []
  }

  function snapshotReady(): ReadyDraftImage[] {
    return images.value.flatMap(({ key, file, status, attachment }) =>
      status === 'ready' && attachment ? [{ key, file, attachment }] : [],
    )
  }

  function restoreReady(saved: ReadyDraftImage[]) {
    images.value = saved.map((image) => ({
      ...image,
      status: 'ready',
      previewUrl: URL.createObjectURL(image.file),
    }))
  }

  onScopeDispose(clear)
  return {
    images,
    readyAttachments,
    readyImageIds,
    hasUploading,
    hasError,
    addFiles,
    paste,
    retry,
    remove,
    clear,
    snapshotReady,
    restoreReady,
  }
}
