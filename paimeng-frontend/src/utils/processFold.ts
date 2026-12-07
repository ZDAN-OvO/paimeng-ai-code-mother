type Step = Exclude<API.AgentProcessItem, { kind: 'reply' }>
export type FoldStep = {
  id: string
  kind: Step['kind']
  label: string
  summary?: string
  status: API.AgentProcessStepStatus
  hasDetail: boolean
  detail?: API.ProcessStepDetail | null
}
type FoldEntry =
  | { kind: 'reply'; id: string; text: string }
  | { kind: 'single'; id: string; step: FoldStep }
  | { kind: 'group'; id: string; label: string; steps: FoldStep[] }

export interface FoldViewModel {
  isLive: boolean
  liveTitle: string
  pendingHistory?: boolean
  durationMs?: number
  outcome?: API.AgentProcessOutcome
  truncated?: boolean
  entries: FoldEntry[]
}

const toolActions: Record<string, { label: string; group: string }> = {
  writeFile: { label: '写入页面内容', group: 'write' },
  modifyFile: { label: '修改页面内容', group: 'write' },
  readFile: { label: '查看项目内容', group: 'read' },
  readDir: { label: '查看项目内容', group: 'read' },
  deleteFile: { label: '移除页面内容', group: 'delete' },
  searchWeb: { label: '搜索资料', group: 'research' },
  fetchWebPage: { label: '读取资料', group: 'research' },
  searchImages: { label: '查找配图', group: 'images' },
  publishImage: { label: '准备图片素材', group: 'publish' },
  agentMemory: { label: '处理长期记忆', group: 'memory' },
  exit: { label: '完成操作', group: 'finish' },
}
const groupLabels: Record<string, (count: number) => string> = {
  write: (count) => '更新 ' + count + ' 项页面内容',
  read: (count) => '查看 ' + count + ' 项项目内容',
  delete: (count) => '移除 ' + count + ' 项页面内容',
  research: (count) => '查阅 ' + count + ' 次资料',
  images: (count) => '查找 ' + count + ' 次配图',
  publish: (count) => '准备 ' + count + ' 项图片素材',
  memory: (count) => '处理 ' + count + ' 项长期记忆',
  finish: (count) => '完成 ' + count + ' 项操作',
}

const MAX_PROCESS_STEPS = 500
const processItemFields = [
  'id',
  'kind',
  'text',
  'toolName',
  'label',
  'target',
  'attempt',
  'status',
  'summary',
] as const

function supportsAudit(step: Step) {
  if (step.kind === 'build') return true
  const name = step.toolName
  return Boolean(
    name &&
    name !== 'exit' &&
    name !== 'agentMemory' &&
    Object.prototype.hasOwnProperty.call(toolActions, name),
  )
}

function stepPriority(step: API.AgentProcessItem) {
  if (step.kind === 'build') return 4
  if (step.kind === 'reply') return 1
  if (step.toolName === 'agentMemory') return 2
  return supportsAudit(step) && step.hasDetail ? 3 : 0
}

function admitStep(items: API.AgentProcessItem[], step: API.AgentProcessItem) {
  if (items.length >= MAX_PROCESS_STEPS) {
    let lowest = Math.min(3, stepPriority(step))
    let oldest = -1
    for (const [index, item] of items.entries()) {
      const priority = stepPriority(item)
      if (priority > lowest || (priority === lowest && oldest >= 0)) continue
      oldest = index
      lowest = priority
      if (lowest === 0) break
    }
    if (oldest === -1) return
    items.splice(oldest, 1)
  }
  items.push(step)
}

function stepLabel(step: Step) {
  if (step.kind === 'tool' && step.toolName === 'agentMemory' && step.label) {
    return '处理' + step.label
  }
  if (step.kind === 'tool') return toolActions[step.toolName ?? '']?.label ?? '处理网站内容'
  return (step.attempt ?? 1) > 1 ? '修复并重新构建（第 ' + step.attempt + ' 次）' : '构建网站'
}

function groupKey(step: API.AgentProcessItem) {
  if (step.kind !== 'tool' || !step.toolName) return
  return toolActions[step.toolName]?.group ?? step.toolName
}

function foldStep(step: Step): FoldStep {
  let summary = step.summary
  if (step.kind === 'tool' && step.target && summary) {
    const group = groupKey(step)
    if (group === 'read' || group === 'write' || group === 'delete') {
      if (step.status === 'completed' && summary.endsWith(step.target)) {
        summary = summary.slice(0, -step.target.length).replace(/[：: ]+$/, '')
      } else if (step.target !== '.') {
        summary = summary.split(step.target).join('相应文件')
      }
    }
  }
  const hasDetail = supportsAudit(step) && Boolean(step.hasDetail)
  return {
    id: step.id,
    kind: step.kind,
    label: stepLabel(step),
    status: step.status,
    summary,
    hasDetail,
    detail: hasDetail ? step.detail : undefined,
  }
}

export function applyProcessStatus(
  items: API.AgentProcessItem[],
  event: API.ChatTaskStatusEvent,
  eventId: string,
) {
  const { phase, itemId, label, summary, toolName, target, attempt } = event
  let step: API.AgentProcessItem
  if (phase === 'process_reply' && itemId && event.text) {
    step = { id: itemId, kind: 'reply', text: event.text }
  } else if (phase === 'building' || phase === 'repairing') {
    step = {
      id: itemId || eventId,
      kind: 'build',
      attempt,
      label,
      status: event.status ?? 'running',
      summary,
      hasDetail: event.hasDetail,
    }
  } else if (phase === 'tool_running' || phase === 'tool_completed' || phase === 'tool_failed') {
    step = {
      id: itemId || eventId,
      kind: 'tool',
      toolName,
      target,
      label,
      status:
        event.status ??
        (phase === 'tool_running' ? 'running' : phase === 'tool_failed' ? 'failed' : 'completed'),
      summary,
      hasDetail: event.hasDetail,
    }
  } else {
    return
  }

  const index = items.findIndex((item) => item.id === step.id)
  if (index >= 0) {
    const previous = items[index]!
    const fields = Object.fromEntries(
      Object.entries(step).filter(([, value]) => value !== undefined),
    )
    step = { ...previous, ...fields } as API.AgentProcessItem
  }

  if (step.kind !== 'reply') {
    // 每个状态帧都是该步骤的最新版本，预算延迟或缺少载荷时清除旧详情。
    const detail =
      supportsAudit(step) && step.hasDetail && !event.detailDeferred ? event.detail : undefined
    if (step.kind === 'tool') step.detail = detail?.kind === 'tool' ? detail : undefined
    else step.detail = detail?.kind === 'build' ? detail : undefined
  }
  if (index < 0) admitStep(items, step)
  else items[index] = step

  if (step.kind === 'reply') return '正在规划网站'
  return '正在' + stepLabel(step)
}

export function buildProcessFold(
  record: API.AgentProcessRecord | null | undefined,
  live?: { items: API.AgentProcessItem[]; title: string },
): FoldViewModel | undefined {
  if (!record && !live) return
  const entries: FoldEntry[] = []
  const items = record?.items ?? live?.items ?? []
  for (let index = 0; index < items.length; index++) {
    const item = items[index]!
    if (item.kind === 'reply') {
      entries.push({ ...item })
      continue
    }
    const key = groupKey(item)
    if (key && items[index + 1] && groupKey(items[index + 1]!) === key) {
      const steps = [foldStep(item)]
      while (items[index + 1] && groupKey(items[index + 1]!) === key) {
        steps.push(foldStep(items[++index] as Step))
      }
      const label = groupLabels[key]?.(steps.length) ?? '处理 ' + steps.length + ' 项网站内容'
      entries.push({ kind: 'group', id: item.id, label, steps })
    } else {
      entries.push({ kind: 'single', id: item.id, step: foldStep(item) })
    }
  }
  return {
    isLive: !!live && !record,
    liveTitle: live?.title ?? '',
    durationMs: record?.durationMs,
    outcome: record?.outcome,
    truncated: record?.truncated,
    entries,
  }
}

export function getProcessMessageContent(
  content: string | null | undefined,
  outcome?: API.AgentProcessOutcome,
) {
  return outcome === 'cancelled' && !content?.trim() ? '已停止生成' : (content ?? '')
}

export function formatProcessDuration(durationMs: number) {
  const seconds = Math.floor(durationMs / 1000)
  if (seconds < 1) return '用时不足 1 秒'
  if (seconds < 60) return '用时 ' + seconds + ' 秒'
  const remainder = seconds % 60
  return '用时 ' + Math.floor(seconds / 60) + ' 分' + (remainder ? ' ' + remainder + ' 秒' : '钟')
}

export function getProcessFoldTitle(model: FoldViewModel) {
  if (model.isLive) return model.liveTitle
  if (model.pendingHistory) return '结果待同步'
  const duration = formatProcessDuration(model.durationMs ?? 0)
  if (model.outcome === 'failed') return '执行失败，' + duration
  if (model.outcome === 'cancelled') return '已停止，' + duration
  return duration
}

export function sameProcessRecord(
  streamed: API.AgentProcessRecord,
  saved: API.AgentProcessRecord | null | undefined,
) {
  if (
    !saved ||
    streamed.version !== saved.version ||
    streamed.startedAt !== saved.startedAt ||
    streamed.finishedAt !== saved.finishedAt ||
    streamed.durationMs !== saved.durationMs ||
    streamed.outcome !== saved.outcome ||
    Boolean(streamed.truncated) !== Boolean(saved.truncated) ||
    streamed.items.length !== saved.items.length
  ) {
    return false
  }

  return streamed.items.every((item, index) => {
    const other = saved.items[index]!
    if (Boolean(Reflect.get(item, 'hasDetail')) !== Boolean(Reflect.get(other, 'hasDetail'))) {
      return false
    }
    return processItemFields.every((key) => Reflect.get(item, key) === Reflect.get(other, key))
  })
}

export function cancelRunningProcessItems(items: API.AgentProcessItem[]): API.AgentProcessItem[] {
  return items.map((item) => {
    if (item.kind === 'reply' || item.status !== 'running') return item
    const cancelled = { status: 'cancelled', summary: '已停止' } as const
    if (
      item.kind === 'tool' &&
      supportsAudit(item) &&
      item.hasDetail &&
      item.detail?.arguments != null
    ) {
      return { ...item, ...cancelled, detail: { ...item.detail, output: null } }
    }
    return { ...item, ...cancelled, hasDetail: false, detail: null }
  })
}
