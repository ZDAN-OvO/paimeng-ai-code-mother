import { resolveAttachmentUrl } from '@/config/env'

const MAX_THUMBNAIL_EDGE = 160
const THUMBNAIL_CONCURRENCY = 3
let active = 0
const queued: (() => void)[] = []

export async function fetchAttachment(path: string, signal: AbortSignal) {
  const response = await fetch(resolveAttachmentUrl(path), {
    credentials: 'include',
    mode: 'cors',
    redirect: 'error',
    signal,
  })
  if (!response.ok) throw new Error('图片读取失败')
  const blob = await response.blob()
  if (!['image/png', 'image/jpeg', 'image/webp', 'image/gif'].includes(blob.type)) {
    throw new Error('图片格式无效')
  }
  return blob
}

async function toThumbnail(image: API.ChatImageAttachment, signal: AbortSignal) {
  const original = await fetchAttachment(image.url, signal)
  if (signal.aborted) return
  const scale = MAX_THUMBNAIL_EDGE / Math.max(image.width, image.height)
  if (scale >= 1) return original

  const width = Math.max(1, Math.round(image.width * scale))
  const height = Math.max(1, Math.round(image.height * scale))
  const bitmap = await createImageBitmap(original, { resizeWidth: width, resizeHeight: height })
  try {
    if (signal.aborted) return
    const canvas = document.createElement('canvas')
    canvas.width = width
    canvas.height = height
    const context = canvas.getContext('2d')
    if (!context) throw new Error('无法创建图片缩略图')
    context.drawImage(bitmap, 0, 0, width, height)
    return await new Promise<Blob>((resolve, reject) => {
      canvas.toBlob(
        (blob) => (blob ? resolve(blob) : reject(new Error('无法创建图片缩略图'))),
        'image/webp',
      )
    })
  } finally {
    bitmap.close()
  }
}

export function loadAttachmentThumbnail(image: API.ChatImageAttachment, signal: AbortSignal) {
  return new Promise<Blob | undefined>((resolve, reject) => {
    const discard = () => {
      const index = queued.indexOf(start)
      if (index >= 0) queued.splice(index, 1)
      resolve(undefined)
    }
    function start() {
      signal.removeEventListener('abort', discard)
      active++
      void toThumbnail(image, signal)
        .then(resolve, reject)
        .finally(() => {
          active--
          queued.shift()?.()
        })
    }
    if (signal.aborted) resolve(undefined)
    else if (active < THUMBNAIL_CONCURRENCY) start()
    else {
      queued.push(start)
      signal.addEventListener('abort', discard, { once: true })
    }
  })
}
