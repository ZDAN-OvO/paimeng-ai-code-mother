import type { FoldStep, FoldViewModel } from './processFold'

export type CachedStepDetail = {
  status: API.AgentProcessStepStatus
  detail?: API.ProcessStepDetail
  request?: 'loading' | 'ready' | 'error' | 'denied'
}

export interface ProcessAuditState {
  messageId?: string
  process?: FoldViewModel
  // 存储已展开分组的成员，结算重排后用成员交集识别分组。
  expandedGroupIds?: Set<string>
  expandedDetailIds?: Set<string>
  stepDetails?: Map<string, CachedStepDetail>
}

export function visibleProcessDetails(model: FoldViewModel | undefined, state: ProcessAuditState) {
  const expanded = state.expandedDetailIds
  if (!expanded?.size) return []
  const steps: FoldStep[] = []
  for (const entry of model?.entries ?? []) {
    if (entry.kind === 'single' && entry.step.hasDetail && expanded.has(entry.id)) {
      steps.push(entry.step)
    }
    if (
      entry.kind === 'group' &&
      entry.steps.some((step) => state.expandedGroupIds?.has(step.id))
    ) {
      steps.push(...entry.steps.filter((step) => step.hasDetail && expanded.has(step.id)))
    }
  }
  return steps
}

export function updateMessageProcess(message: ProcessAuditState, process?: FoldViewModel) {
  const previous = message.process
  const groups = message.expandedGroupIds
  const details = message.expandedDetailIds
  const visibleDetails = new Set(visibleProcessDetails(previous, message).map(({ id }) => id))

  message.process = process
  const entries = process?.entries ?? []
  const retained = new Set<string>()
  const withDetail = new Set<string>()
  for (const entry of entries) {
    if (entry.kind === 'reply') continue
    for (const step of entry.kind === 'group' ? entry.steps : [entry.step]) {
      retained.add(step.id)
      if (!step.hasDetail) {
        details?.delete(step.id)
        continue
      }
      withDetail.add(step.id)
      const cache = message.stepDetails?.get(step.id)
      if (step.detail && !message.messageId) {
        if (cache?.detail === step.detail && cache.status === step.status) continue
        const detail =
          step.status === 'cancelled' && step.detail.kind === 'tool'
            ? { ...step.detail, output: null }
            : step.detail
        const cacheByStep = (message.stepDetails ??= new Map())
        cacheByStep.set(step.id, { status: step.status, detail })
      } else if (
        !process?.isLive &&
        step.status === 'cancelled' &&
        cache?.status === 'running' &&
        cache.detail?.kind === 'tool'
      ) {
        message.stepDetails?.set(step.id, {
          status: 'cancelled',
          detail: { ...cache.detail, output: null },
        })
      } else if (process?.isLive || cache?.status !== step.status) {
        message.stepDetails?.delete(step.id)
      }
    }
    if (
      entry.kind === 'group' &&
      entry.steps.some(
        (step) => groups?.has(step.id) || (step.hasDetail && visibleDetails.has(step.id)),
      )
    ) {
      const members = (message.expandedGroupIds ??= new Set())
      for (const step of entry.steps) members.add(step.id)
    }
  }
  for (const id of message.stepDetails?.keys() ?? []) {
    if (!withDetail.has(id)) message.stepDetails?.delete(id)
  }
  // 完整回放时，尚未重放到的成员在下一帧仍可恢复展开态。
  const previousIds =
    previous?.entries.flatMap((entry) =>
      entry.kind === 'group' ? entry.steps.map(({ id }) => id) : [entry.id],
    ) ?? []
  for (const id of process?.isLive ? previousIds : (groups ?? [])) {
    if (!retained.has(id)) groups?.delete(id)
  }
  for (const id of process?.isLive ? previousIds : (details ?? [])) {
    if (!retained.has(id)) details?.delete(id)
  }
}
