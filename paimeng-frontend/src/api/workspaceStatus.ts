import request from '@/request'

export function getWorkspaceStatus(appId: string, signal: AbortSignal) {
  return request.get<API.ChatTaskResponse<API.WorkspaceStatus>>('/app/workspace/status', {
    params: { appId },
    signal,
    timeout: 5000,
  })
}
