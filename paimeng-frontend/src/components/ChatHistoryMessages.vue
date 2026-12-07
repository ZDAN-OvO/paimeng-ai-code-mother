<script lang="ts">
import type { ProcessAuditState } from '@/utils/processAudit'

export interface ChatHistoryMessage extends ProcessAuditState {
  key: string
  type: 'user' | 'ai'
  content: string
  attachments?: API.ChatImageAttachment[] | null
  allowImageRequests?: boolean
  processOpen?: boolean
  error?: string
}
</script>

<script setup lang="ts" generic="Message extends ChatHistoryMessage">
import AgentProcessFold from '@/components/AgentProcessFold.vue'
import MarkdownRenderer from '@/components/MarkdownRenderer.vue'
import MessageImageGrid from '@/components/MessageImageGrid.vue'
import { getProcessStepDetail } from '@/api/chatHistoryController'
import type { FoldStep } from '@/utils/processFold'

const props = defineProps<{
  messages: readonly Message[]
  restricted?: boolean
  canViewDetails?: boolean
  appId?: string
  auditSignal?: AbortSignal
}>()
const emit = defineEmits<{ 'update:process-open': [entry: Message, open: boolean] }>()

async function loadStepDetail(entry: Message, step: FoldStep, retry?: boolean) {
  const { appId, auditSignal } = props
  if (
    !props.canViewDetails ||
    !appId ||
    !entry.messageId ||
    !step.hasDetail ||
    auditSignal?.aborted
  )
    return
  const messageId = entry.messageId
  const { id: stepId, status } = step
  entry.stepDetails ??= new Map()
  const cache = entry.stepDetails
  const cached = cache.get(stepId)
  if (cached?.request && (!retry || cached.request === 'loading' || cached.request === 'ready'))
    return
  cache.set(stepId, { status, detail: cached?.detail, request: 'loading' })
  const pending = cache.get(stepId)
  const isCurrent = () =>
    !auditSignal?.aborted &&
    props.canViewDetails &&
    props.appId === appId &&
    cache.get(stepId) === pending

  try {
    const {
      data: { code, data },
    } = await getProcessStepDetail(appId, messageId, stepId, auditSignal)
    if (!isCurrent()) return
    if ([40100, 40101, 40300].includes(code)) {
      cache.set(stepId, { status, request: 'denied' })
    } else if (
      code === 0 &&
      data &&
      String(data.messageId) === messageId &&
      data.stepId === stepId &&
      data.kind === step.kind &&
      data.detail?.kind === step.kind &&
      data.status === status
    ) {
      cache.set(stepId, { status, detail: data.detail, request: 'ready' })
    } else {
      cache.set(stepId, { status, request: 'error' })
    }
  } catch (error) {
    if (!isCurrent()) return
    const httpStatus = (error as { response?: { status?: number } } | null)?.response?.status
    cache.set(stepId, {
      status,
      request: httpStatus === 401 || httpStatus === 403 ? 'denied' : 'error',
    })
  }
}
</script>

<template>
  <div class="chat-history-messages">
    <div v-for="entry in messages" :key="entry.key" class="message-item">
      <div v-if="entry.type === 'user'" class="user-message">
        <div v-if="entry.content" class="user-message-text">{{ entry.content }}</div>
        <MessageImageGrid
          v-if="entry.attachments?.length"
          :attachments="entry.attachments"
          :allow-image-requests="entry.allowImageRequests ?? true"
        />
      </div>
      <div v-else class="ai-message">
        <span class="ai-mark" aria-hidden="true">✱</span>
        <div class="ai-content">
          <strong class="ai-name">派蒙</strong>
          <AgentProcessFold
            v-if="entry.process"
            :model="entry.process"
            :restricted="restricted"
            :open="entry.processOpen ?? false"
            :show-divider="Boolean(entry.content.trim() || entry.error)"
            :audit="entry"
            :can-view-details="canViewDetails"
            :load-step-detail="(step, retry) => loadStepDetail(entry, step, retry)"
            @update:open="emit('update:process-open', entry, $event)"
          />
          <MarkdownRenderer
            v-if="entry.content.trim()"
            :content="entry.content"
            :restricted="restricted"
          />
          <div v-if="entry.error" class="task-error" role="status">{{ entry.error }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.chat-history-messages {
  display: grid;
  gap: 23px;
  min-width: 0;
}
.user-message {
  width: fit-content;
  max-width: 86%;
  margin-left: auto;
  padding: 12px 13px;
  border: 1px solid var(--line);
  border-radius: 12px 12px 4px 12px;
  background: var(--bubble);
  line-height: 1.8;
  overflow-wrap: anywhere;
}
.user-message-text {
  white-space: pre-wrap;
}
.user-message-text + :deep(.message-image-grid) {
  margin-top: 7px;
}
.ai-message {
  display: grid;
  grid-template-columns: 28px minmax(0, 1fr);
  align-items: start;
  gap: 10px;
}
.ai-mark {
  display: grid;
  width: 28px;
  height: 28px;
  place-items: center;
  border-radius: 8px;
  background: var(--ink);
  color: var(--white);
  font-size: 17px;
}
.ai-name {
  display: block;
  margin: 2px 0 5px;
  font-size: 13px;
}
.ai-content :deep(.markdown-content) {
  overflow-wrap: anywhere;
}
.ai-content :deep(p:last-child) {
  margin-bottom: 0;
}
.ai-content :deep(pre),
.ai-content :deep(table) {
  display: block;
  max-width: 100%;
  overflow-x: auto;
}
.ai-content :deep(img) {
  max-width: 100%;
  height: auto;
}
.task-error {
  margin-top: 7px;
  color: #a33227;
  font-size: 13px;
}
</style>
