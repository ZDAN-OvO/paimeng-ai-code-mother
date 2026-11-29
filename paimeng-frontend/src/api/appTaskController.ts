import request from '@/request'
import { API_BASE_URL } from '@/config/env'

export function createChatTask(data: API.CreateChatTaskRequest, signal?: AbortSignal) {
  return request.post<API.ChatTaskResponse<API.CreateChatTaskResult>>('/app/chat/tasks', data, {
    signal,
  })
}

export function getActiveChatTask(appId: string, signal?: AbortSignal, timeout?: number) {
  return request.get<API.ChatTaskResponse<API.ActiveChatTask | null>>('/app/chat/tasks/active', {
    params: { appId },
    signal,
    timeout,
  })
}

export function buildTaskEventsUrl(taskId: string, lastEventId?: string) {
  const base = (request.defaults.baseURL || API_BASE_URL).replace(/\/$/, '')
  const path = `${base}/app/chat/tasks/${encodeURIComponent(taskId)}/events`
  if (!lastEventId) return path
  return `${path}?${new URLSearchParams({ lastEventId })}`
}

export function cancelChatTask(taskId: string, signal?: AbortSignal) {
  return request.post<API.ChatTaskResponse<API.CancelChatTaskResult>>(
    `/app/chat/tasks/${encodeURIComponent(taskId)}/cancel`,
    undefined,
    { signal, timeout: 10_000 },
  )
}

export function uploadChatImage(file: File, signal?: AbortSignal) {
  const body = new FormData()
  body.append('file', file)
  return request.post<API.ChatTaskResponse<API.ChatImageAttachment>>(
    '/app/chat/images/upload',
    body,
    {
      signal,
      timeout: 30_000,
    },
  )
}
