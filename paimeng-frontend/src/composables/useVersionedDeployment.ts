import { ref } from 'vue'
import { confirmAppDeployment, publishAppDeployment } from '@/api/appSourceController'

export interface ArtifactPreview {
  artifactId: string
  commitId: string
  url: string
  expiresAt?: string | null
}

export interface AlternatePreview {
  target: ArtifactPreview
  kind: 'history' | 'previous'
}

export interface DeployConfirmation {
  target: ArtifactPreview
  alternate?: AlternatePreview
  phase: 'loading' | 'ready' | 'publishing' | 'expired' | 'error'
  expiresAt?: string
  feedback?: string
  retry?: boolean
}

interface DeploymentContext {
  appId: string
  signal: AbortSignal
}

export function useVersionedDeployment(onPublished: (publication: API.AppPublication) => void) {
  const deployConfirmation = ref<DeployConfirmation>()
  let context: DeploymentContext | undefined
  // 凭证仅随当前弹窗存放在内存中，不进入响应式状态、路由或日志。
  let deploymentToken: string | undefined
  let confirmationTimer: ReturnType<typeof setTimeout> | undefined

  async function openDeployConfirmation(
    page: DeploymentContext,
    target: ArtifactPreview,
    alternate?: AlternatePreview,
  ) {
    if (page.signal.aborted || deployConfirmation.value) return
    context = page
    deployConfirmation.value = { target, alternate, phase: 'loading' }
    await loadConfirmation(page, deployConfirmation.value)
  }

  async function requestDeployConfirmation() {
    const dialog = deployConfirmation.value
    if (context && dialog?.phase === 'error') await loadConfirmation(context, dialog)
  }

  async function loadConfirmation(page: DeploymentContext, dialog: DeployConfirmation) {
    dialog.phase = 'loading'
    dialog.feedback = '正在获取部署确认…'
    let unavailable = false
    try {
      const res = await confirmAppDeployment(page.appId, dialog.target.artifactId, page.signal)
      if (page.signal.aborted || deployConfirmation.value !== dialog) return
      const confirmation = res.data.data
      unavailable = res.data.code === 40400
      if (
        res.data.code !== 0 ||
        confirmation?.artifactId !== dialog.target.artifactId ||
        confirmation.commitId !== dialog.target.commitId ||
        typeof confirmation.token !== 'string' ||
        !confirmation.token ||
        !Number.isFinite(Date.parse(confirmation.expiresAt))
      ) {
        throw new Error('部署确认无效')
      }
      deploymentToken = confirmation.token
      dialog.expiresAt = confirmation.expiresAt
      dialog.phase = 'ready'
      dialog.feedback = undefined
      scheduleConfirmationExpiry(dialog)
    } catch {
      if (page.signal.aborted || deployConfirmation.value !== dialog) return
      dialog.phase = 'error'
      dialog.feedback = unavailable ? '该预览已过期或不可用。' : '暂时无法获取部署确认，请重试。'
    }
  }

  function expireConfirmation(dialog: DeployConfirmation) {
    deploymentToken = undefined
    dialog.phase = 'expired'
    dialog.feedback = '部署确认已过期或失效。备份仍可继续，请打开原预览并重新确认。'
  }

  function confirmationRemaining(dialog: DeployConfirmation) {
    return Date.parse(dialog.expiresAt ?? '') - Date.now()
  }

  function scheduleConfirmationExpiry(dialog: DeployConfirmation) {
    const remaining = confirmationRemaining(dialog)
    if (remaining <= 0) {
      if (dialog.phase !== 'publishing') expireConfirmation(dialog)
      return
    }
    confirmationTimer = setTimeout(
      () => {
        if (deployConfirmation.value === dialog) scheduleConfirmationExpiry(dialog)
      },
      Math.min(remaining, 2_147_483_647),
    )
  }

  async function publishConfirmedDeployment() {
    const page = context
    const dialog = deployConfirmation.value
    if (!page || !dialog || dialog.phase !== 'ready' || !deploymentToken) return
    if (confirmationRemaining(dialog) <= 0) {
      expireConfirmation(dialog)
      return
    }

    dialog.phase = 'publishing'
    dialog.feedback = '正在核验备份并发布…'
    try {
      const res = await publishAppDeployment(page.appId, deploymentToken, page.signal)
      if (page.signal.aborted || deployConfirmation.value !== dialog) return
      const publication = res.data.data
      if (
        res.data.code !== 0 ||
        publication?.artifactId !== dialog.target.artifactId ||
        publication.commitId !== dialog.target.commitId
      ) {
        throw new Error('发布结果与确认目标不一致')
      }
      switch (publication.status) {
        case 'PUBLISHED':
          resetDeployConfirmation()
          onPublished(publication)
          return
        case 'CONFIRMATION_EXPIRED':
          expireConfirmation(dialog)
          return
        case 'BACKUP_PENDING':
          dialog.feedback = '该版本的备份还未完成，可稍后重试发布。'
          break
        case 'BACKUP_UNVERIFIED':
          dialog.feedback = '该版本的备份暂时无法核验，可稍后重试发布。'
          break
        default:
          throw new Error('未知发布状态')
      }
    } catch {
      if (page.signal.aborted || deployConfirmation.value !== dialog) return
      dialog.feedback = '暂时无法确认发布结果，可使用本次确认重试。'
    }
    dialog.phase = 'ready'
    dialog.retry = true
    if (confirmationRemaining(dialog) <= 0) expireConfirmation(dialog)
  }

  function closeDeployConfirmation() {
    if (deployConfirmation.value?.phase !== 'publishing') resetDeployConfirmation()
  }

  function resetDeployConfirmation() {
    clearTimeout(confirmationTimer)
    confirmationTimer = undefined
    deploymentToken = undefined
    context = undefined
    deployConfirmation.value = undefined
  }

  return {
    deployConfirmation,
    openDeployConfirmation,
    requestDeployConfirmation,
    publishConfirmedDeployment,
    closeDeployConfirmation,
    resetDeployConfirmation,
  }
}
