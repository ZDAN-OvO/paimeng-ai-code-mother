import request from '@/request'

export function getAppSourceStatus(appId: string, signal: AbortSignal) {
  return request.get<API.ChatTaskResponse<API.AppSourceStatus>>('/app/source/status', {
    params: { appId },
    signal,
  })
}

export function confirmAppDeployment(appId: string, artifactId: string, signal: AbortSignal) {
  return request.post<API.ChatTaskResponse<API.AppDeploymentConfirmation>>(
    '/app/deploy/confirm',
    { appId, artifactId },
    { signal },
  )
}

export function publishAppDeployment(
  appId: string,
  confirmationToken: string,
  signal: AbortSignal,
) {
  return request.post<API.ChatTaskResponse<API.AppPublication>>(
    '/app/deploy/publish',
    { appId, confirmationToken },
    { signal },
  )
}
