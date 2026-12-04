import { CodeGenTypeEnum } from '@/utils/codeGenTypes.ts'

const DEPLOY_DOMAIN = import.meta.env.VITE_DEPLOY_DOMAIN ?? 'http://127.0.0.1'
export const API_BASE_URL = import.meta.env.VITE_API_BASE_URL || 'http://localhost:8123/api'
export const STATIC_BASE_URL =
  import.meta.env.VITE_STATIC_BASE_URL || 'http://127.0.0.1:8123/api/static'

export function getDeployBaseUrl(pageOrigin = window.location.origin) {
  const configured = DEPLOY_DOMAIN.trim()
  const origin = /^https?:\/\/([a-z0-9.-]+|\[[a-f0-9:.]+\])(?::\d+)?\/?$/i.exec(configured)
  if (!origin) return ''

  try {
    const deploy = new URL(configured)
    const host = (url: URL) => url.hostname.replace(/\.$/, '')
    // 禁止浏览器将非标准写法解释为另一个 IPv4 地址。
    if (/^[\d.]+$/.test(deploy.hostname) && host(deploy) !== origin[1]) return ''
    const api = new URL(API_BASE_URL, pageOrigin)
    // 登录 Cookie 按主机隔离，同一主机换端口仍会共享 Cookie。
    if (host(deploy) === host(api) || host(deploy) === host(new URL(pageOrigin))) return ''
    return configured.replace(/\/$/, '')
  } catch {
    return ''
  }
}

export function getDeployUrl(deployKey: string) {
  if (!/^[A-Za-z0-9_-]+$/.test(deployKey)) return ''
  const base = getDeployBaseUrl()
  return base ? base + '/' + deployKey + '/' : ''
}

export function resolveAttachmentUrl(
  path: string,
  apiBase = API_BASE_URL,
  pageOrigin = window.location.origin,
) {
  // 只接受鉴权接口提供的稳定路径，避免向其他来源发送带凭据的请求。
  if (!/^\/api\/app\/chat\/images\/[1-9]\d*\/content$/.test(path)) {
    throw new Error('图片地址无效')
  }
  const api = new URL(apiBase, pageOrigin)
  return new URL(path, api.origin).href
}

function getStaticPreviewBase(pageOrigin: string) {
  try {
    if (!/^https?:\/\/[^/?#@\\\s]+(?:\/[^?#\\\s]*)?(?![\s\S])/i.test(STATIC_BASE_URL)) return
    const preview = new URL(STATIC_BASE_URL)
    const api = new URL(API_BASE_URL, pageOrigin)
    const host = (url: URL) => url.hostname.replace(/\.$/, '')
    // Cookie 以主机隔离，换端口不能隔离登录 Cookie。
    if (
      preview.username ||
      preview.password ||
      !['https:', 'http:'].includes(preview.protocol) ||
      host(preview) === host(api) ||
      host(preview) === host(new URL(pageOrigin))
    ) {
      return
    }
    return preview
  } catch {
    return undefined
  }
}

export function getStaticPreviewUrl(
  codeGenType: string,
  appId: string,
  pageOrigin = window.location.origin,
) {
  const preview = getStaticPreviewBase(pageOrigin)
  if (!preview) return ''
  const baseUrl = preview.href.replace(/\/$/, '') + '/' + codeGenType + '_' + appId + '/'
  return codeGenType === CodeGenTypeEnum.VUE_PROJECT ? baseUrl + 'dist/index.html' : baseUrl
}

export function getLegacyDeliveryPreviewUrl(
  path: unknown,
  appId: string,
  pageOrigin = window.location.origin,
) {
  const match =
    typeof path === 'string' &&
    /^\/api\/static\/legacy\/([1-9][0-9]{0,18})\/[1-9][0-9]{0,11}\.[A-Za-z0-9_-]{43}\/(?![\s\S])/.exec(path)
  if (!match || match[1] !== appId) return ''
  const preview = getStaticPreviewBase(pageOrigin)
  return preview ? preview.origin + path : ''
}

export function getVersionedPreviewUrl(path: unknown, pageOrigin = window.location.origin) {
  // 产物地址是能力链接，只允许 Java 返回的完整规范路径。
  if (
    typeof path !== 'string' ||
    !/^\/api\/static\/v\/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\/(?![\s\S])/.test(path)
  ) {
    return ''
  }
  const preview = getStaticPreviewBase(pageOrigin)
  return preview ? preview.origin + path : ''
}
