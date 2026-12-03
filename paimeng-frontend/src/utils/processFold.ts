type Step = Exclude<API.AgentProcessItem, { kind: 'reply' }>
type FoldStep = { id: string; label: string; summary?: string; status: API.AgentProcessStepStatus }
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
  sourceLog: { label: '查看源码版本历史', group: 'source-history' },
  sourceDiff: { label: '比较源码版本', group: 'source-history' },
  sourceShow: { label: '查看历史文件内容', group: 'source-history' },
  previewSourceVersion: { label: '构建历史预览', group: 'history-preview' },
  sourceCommit: { label: '保存源码版本', group: 'source-commit' },
  restoreSourceFile: { label: '恢复历史文件', group: 'restore-source' },
  restoreSourceVersion: { label: '恢复源码版本', group: 'restore-source' },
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
  'source-history': (count) => '查阅 ' + count + ' 项源码历史',
  'history-preview': (count) => '构建 ' + count + ' 次历史预览',
  'source-commit': (count) => '保存 ' + count + ' 次源码版本',
  'restore-source': (count) => '恢复 ' + count + ' 项历史内容',
  finish: (count) => '完成 ' + count + ' 项操作',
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
  return { id: step.id, label: stepLabel(step), status: step.status, summary }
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
    }
  } else if (phase === 'tool_running' || phase === 'tool_completed' || phase === 'tool_failed') {
    step = {
      id: itemId || eventId,
      kind: 'tool',
      toolName,
      target,
      label,
      status:
        phase === 'tool_running' ? 'running' : phase === 'tool_failed' ? 'failed' : 'completed',
      summary,
    }
  } else {
    return
  }

  const index = items.findIndex((item) => item.id === step.id)
  if (index < 0) {
    if (items.length < 200) items.push(step)
  } else {
    const previous = items[index]!
    const fields = Object.fromEntries(
      Object.entries(step).filter(([, value]) => value !== undefined),
    )
    step = { ...previous, ...fields } as API.AgentProcessItem
    items[index] = step
  }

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
    streamed.items.length !== saved.items.length
  ) {
    return false
  }

  return streamed.items.every((item, index) => {
    const other = saved.items[index]!
    return Object.keys({ ...item, ...other }).every(
      (key) => Reflect.get(item, key) === Reflect.get(other, key),
    )
  })
}
