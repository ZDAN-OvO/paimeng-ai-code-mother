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

export function getStaticPreviewUrl(
  codeGenType: string,
  appId: string,
  pageOrigin = window.location.origin,
) {
  let preview: URL
  try {
    preview = new URL(STATIC_BASE_URL)
  } catch {
    return ''
  }
  const api = new URL(API_BASE_URL, pageOrigin)
  // Cookie 以主机隔离，换端口不能隔离登录 Cookie。
  if (
    preview.username ||
    preview.password ||
    preview.search ||
    preview.hash ||
    !['https:', 'http:'].includes(preview.protocol) ||
    preview.hostname === api.hostname ||
    preview.hostname === new URL(pageOrigin).hostname
  ) {
    return ''
  }
  const baseUrl = preview.href.replace(/\/$/, '') + '/' + codeGenType + '_' + appId + '/'
  return codeGenType === CodeGenTypeEnum.VUE_PROJECT ? baseUrl + 'dist/index.html' : baseUrl
}
