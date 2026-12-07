<template>
  <section class="creation-shell admin-page admin-chat-detail">
    <div class="admin-content">
      <RouterLink class="detail-back" :to="{ name: '对话管理', query: route.query }">
        <ArrowLeftOutlined aria-hidden="true" />
        返回对话管理
      </RouterLink>
      <header class="detail-heading">
        <div class="detail-identity">
          <h1>{{ app?.appName || '对话详情' }}</h1>
          <a-tag v-if="app?.codeGenType" class="admin-tag">{{
            formatCodeGenType(app.codeGenType)
          }}</a-tag>
        </div>
        <a-button
          v-if="previewUrl"
          class="admin-secondary"
          aria-controls="admin-chat-preview"
          :aria-expanded="!previewCollapsed"
          @click="previewCollapsed = !previewCollapsed"
        >
          {{ previewCollapsed ? '展开预览' : '收起预览' }}
        </a-button>
      </header>

      <div v-if="!app" class="detail-state" role="status">
        <template v-if="appLoading"><a-spin size="small" /> 正在加载应用…</template>
        <template v-else>
          {{ appError }}
          <a-button v-if="appId" class="admin-secondary" size="small" @click="loadDetail"
            >重试</a-button
          >
        </template>
      </div>

      <div v-else class="detail-panels" :class="{ 'with-preview': !previewCollapsed }">
        <section class="detail-chat" aria-labelledby="admin-chat-history-title">
          <div class="detail-panel-heading">
            <h2 id="admin-chat-history-title">对话历史</h2>
            <span class="admin-muted">只读</span>
          </div>
          <div ref="historyContainer" class="detail-history">
            <div v-if="historyLoading && !messages.length" class="detail-state" role="status">
              <a-spin size="small" /> 正在加载历史消息…
            </div>
            <div v-else-if="historyFailed" class="detail-state" role="status">
              加载历史消息失败
              <a-button class="admin-secondary" size="small" @click="loadHistory">重试</a-button>
            </div>
            <div v-else-if="!messages.length" class="detail-state" role="status">暂无历史消息</div>
            <div v-else-if="historyCursor" class="load-older">
              <a-button class="admin-secondary" :loading="historyLoading" @click="loadHistory">
                加载更多历史消息
              </a-button>
            </div>
            <ChatHistoryMessages
              :messages="messages"
              restricted
              can-view-details
              :app-id="appId"
              :audit-signal="detailRequest?.signal"
              @update:process-open="setProcessOpen"
            />
          </div>
        </section>

        <WorkspacePreview
          v-if="!previewCollapsed"
          id="admin-chat-preview"
          class="detail-preview"
          role="region"
          aria-labelledby="admin-chat-preview-title"
          :viewport="previewViewport"
        >
          <template #toolbar>
            <div class="detail-panel-heading detail-preview-toolbar">
              <h2 id="admin-chat-preview-title">应用预览</h2>
              <div v-if="previewUrl" class="preview-address" :title="previewUrl">
                <LinkOutlined aria-hidden="true" />
                <span>{{ previewUrl }}</span>
              </div>
              <div v-if="previewUrl" class="detail-preview-actions">
                <div class="preview-switch" aria-label="预览尺寸" role="group">
                  <button
                    type="button"
                    class="preview-control"
                    title="桌面预览"
                    aria-label="桌面预览"
                    :aria-pressed="previewViewport === 'desktop'"
                    @click="previewViewport = 'desktop'"
                  >
                    <DesktopOutlined />
                  </button>
                  <button
                    type="button"
                    class="preview-control"
                    title="手机预览"
                    aria-label="手机预览"
                    :aria-pressed="previewViewport === 'phone'"
                    @click="previewViewport = 'phone'"
                  >
                    <MobileOutlined />
                  </button>
                </div>
                <div class="preview-switch" aria-label="预览缩放" role="group">
                  <button
                    type="button"
                    class="preview-control"
                    title="缩小预览"
                    aria-label="缩小预览"
                    :disabled="previewScale <= 0.5"
                    @click="previewScale -= 0.25"
                  >
                    <ZoomOutOutlined />
                  </button>
                  <output class="preview-scale" aria-label="预览缩放比例"
                    >{{ previewScale * 100 }}%</output
                  >
                  <button
                    type="button"
                    class="preview-control"
                    title="放大预览"
                    aria-label="放大预览"
                    :disabled="previewScale >= 1.5"
                    @click="previewScale += 0.25"
                  >
                    <ZoomInOutlined />
                  </button>
                </div>
                <button
                  type="button"
                  class="preview-control"
                  title="刷新预览"
                  aria-label="刷新预览"
                  :disabled="previewChecking"
                  @click="checkPreview"
                >
                  <ReloadOutlined />
                </button>
                <a
                  class="preview-control"
                  :href="previewUrl"
                  target="_blank"
                  rel="noopener noreferrer"
                  title="新窗口打开"
                  aria-label="新窗口打开"
                >
                  <ExportOutlined />
                </a>
              </div>
            </div>
          </template>
          <iframe
            v-if="previewUrl"
            :key="previewKey"
            class="detail-preview-frame"
            :style="{ '--preview-scale': previewScale }"
            :src="previewUrl"
            title="应用预览"
            sandbox="allow-scripts allow-same-origin"
          />
          <div v-else class="detail-state preview-empty" role="status">
            <template v-if="previewChecking"><a-spin size="small" /> 正在检查预览…</template>
            <template v-else>
              暂无可用预览
              <a-button class="admin-secondary" size="small" @click="checkPreview"
                >重新检查</a-button
              >
            </template>
          </div>
        </WorkspacePreview>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  ArrowLeftOutlined,
  DesktopOutlined,
  ExportOutlined,
  LinkOutlined,
  MobileOutlined,
  ReloadOutlined,
  ZoomInOutlined,
  ZoomOutOutlined,
} from '@ant-design/icons-vue'
import { getAppVoByIdByAdmin } from '@/api/appController'
import { listAppChatHistory } from '@/api/chatHistoryController'
import ChatHistoryMessages, { type ChatHistoryMessage } from '@/components/ChatHistoryMessages.vue'
import WorkspacePreview from '@/components/WorkspacePreview.vue'
import { getStaticPreviewUrl } from '@/config/env'
import { useLoginUserStore } from '@/stores/loginUser'
import { CodeGenTypeEnum, formatCodeGenType } from '@/utils/codeGenTypes'
import { buildProcessFold, getProcessMessageContent } from '@/utils/processFold'
import '@/assets/creation.css'
import './admin.css'

type HistoryCursor = { lastCreateTime: string; lastId: string }

const HISTORY_PAGE_SIZE = 10
const route = useRoute()
const loginUserStore = useLoginUserStore()
const appId = computed(() => {
  const id = route.params.id
  if (typeof id !== 'string' || !/^[1-9]\d{0,18}$/.test(id)) return ''
  return id.length < 19 || id <= '9223372036854775807' ? id : ''
})
const viewerId = computed(() => loginUserStore.loginUser.id)
const app = ref<API.AppVO>()
const appLoading = ref(false)
const appError = ref('')
const messages = ref<ChatHistoryMessage[]>([])
const historyContainer = ref<HTMLElement>()
const historyCursor = ref<HistoryCursor>()
const historyLoading = ref(false)
const historyFailed = ref(false)
const previewUrl = ref('')
const previewKey = ref(0)
const previewChecking = ref(false)
const previewCollapsed = ref(false)
const previewViewport = ref<'desktop' | 'phone'>('desktop')
const previewScale = ref(1)
let detailRequest: AbortController | undefined

function toMessage(record: API.ChatHistory, fallbackKey: string): ChatHistoryMessage {
  const type = record.messageType === 'user' ? 'user' : 'ai'
  const userId = viewerId.value

  return {
    key: record.id ? `history:${record.id}` : fallbackKey,
    messageId: record.id == null ? undefined : String(record.id),
    type,
    content: getProcessMessageContent(record.message, record.processRecord?.outcome),
    attachments: record.attachments,
    allowImageRequests:
      userId != null && record.userId != null && String(userId) === String(record.userId),
    process: buildProcessFold(record.processRecord),
    processOpen: false,
  }
}

async function loadDetail() {
  detailRequest?.abort()
  app.value = undefined
  appError.value = ''
  messages.value = []
  historyCursor.value = undefined
  historyLoading.value = false
  historyFailed.value = false
  previewUrl.value = ''
  previewChecking.value = false
  previewCollapsed.value = false
  previewViewport.value = 'desktop'
  previewScale.value = 1

  const id = appId.value
  if (!id) {
    appLoading.value = false
    appError.value = '应用 ID 无效'
    return
  }

  const request = new AbortController()
  detailRequest = request
  appLoading.value = true
  try {
    const response = await getAppVoByIdByAdmin(
      { id: id as unknown as number },
      { signal: request.signal },
    )
    if (request.signal.aborted) return
    if (response.data.code !== 0 || !response.data.data) {
      appError.value = response.data.message || '加载应用失败'
      return
    }
    app.value = response.data.data
    void loadHistory()
    void checkPreview()
  } catch {
    if (!request.signal.aborted) appError.value = '加载应用失败'
  } finally {
    if (!request.signal.aborted) appLoading.value = false
  }
}

async function loadHistory() {
  const signal = detailRequest?.signal
  if (!signal || signal.aborted || historyLoading.value) return
  const cursor = historyCursor.value
  historyLoading.value = true
  historyFailed.value = false

  try {
    const response = await listAppChatHistory(
      { appId: appId.value, pageSize: HISTORY_PAGE_SIZE, ...cursor },
      { signal },
    )
    if (signal.aborted) return
    if (response.data.code !== 0 || !response.data.data) throw new Error('加载历史消息失败')

    const records = response.data.data.records ?? []
    const oldest = records[records.length - 1]
    const nextCursor =
      records.length === HISTORY_PAGE_SIZE && oldest?.createTime && oldest.id
        ? { lastCreateTime: oldest.createTime, lastId: String(oldest.id) }
        : undefined
    const incoming = records
      .map((record, index) => toMessage(record, `history:${cursor?.lastId ?? 'latest'}:${index}`))
      .reverse()

    const container = historyContainer.value
    const previousHeight = container?.scrollHeight ?? 0
    const previousTop = container?.scrollTop ?? 0
    historyCursor.value = nextCursor
    messages.value.unshift(...incoming)
    await nextTick()
    if (container && !signal.aborted) {
      // 插入更早的消息后，保留当前阅读位置。
      container.scrollTop = cursor
        ? previousTop + container.scrollHeight - previousHeight
        : container.scrollHeight
    }
  } catch {
    if (!signal.aborted) historyFailed.value = true
  } finally {
    if (!signal.aborted) historyLoading.value = false
  }
}

function setProcessOpen(entry: ChatHistoryMessage, open: boolean) {
  entry.processOpen = open
}

async function checkPreview() {
  const signal = detailRequest?.signal
  if (!app.value || !signal || signal.aborted || previewChecking.value) return
  const url = getStaticPreviewUrl(app.value.codeGenType || CodeGenTypeEnum.HTML, appId.value)
  if (!url) return

  previewChecking.value = true
  try {
    const response = await fetch(url, { credentials: 'omit', cache: 'no-store', signal })
    void response.body?.cancel().catch(() => {})
    if (signal.aborted) return
    const isHtml = response.headers.get('content-type')?.startsWith('text/html')
    previewUrl.value = response.ok && isHtml ? url : ''
    if (previewUrl.value) previewKey.value++
  } catch {
    if (!signal.aborted) previewUrl.value = ''
  } finally {
    if (!signal.aborted) previewChecking.value = false
  }
}

watch([appId, viewerId], loadDetail, { immediate: true })
onBeforeUnmount(() => detailRequest?.abort())
</script>

<style scoped>
.admin-chat-detail .admin-content {
  max-width: 1600px;
}

.detail-back {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
  color: var(--muted);
  font-size: 13px;
}

.detail-back:hover {
  color: var(--orange-ink);
}

.detail-heading,
.detail-identity {
  display: flex;
  align-items: center;
  gap: 10px;
}

.detail-heading {
  justify-content: space-between;
  margin-bottom: 16px;
}

.detail-identity {
  min-width: 0;
  flex-wrap: wrap;
}

.detail-identity h1 {
  margin: 0;
}

.detail-panels {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  height: clamp(460px, calc(100dvh - 164px), 900px);
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--white);
}

.detail-panels.with-preview {
  grid-template-columns: minmax(300px, 0.66fr) minmax(0, 1fr);
}

.detail-chat {
  display: flex;
  min-height: 0;
  min-width: 0;
  flex-direction: column;
}

.detail-panel-heading {
  display: flex;
  min-height: 59px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 16px;
  border-bottom: 1px solid var(--line);
  background: var(--white);
  color: var(--muted);
  font-size: 13px;
}

.detail-panel-heading h2 {
  margin: 0;
  color: var(--ink);
  font-size: 14px;
  font-weight: 650;
}

.detail-history {
  flex: 1;
  overflow: auto;
  padding: 20px;
  scrollbar-width: thin;
}

.detail-history > :deep(.chat-history-messages),
.load-older {
  max-width: 760px;
  margin-inline: auto;
}

.load-older {
  margin-bottom: 20px;
  text-align: center;
}

.detail-state {
  display: flex;
  min-height: 105px;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 14px;
  color: var(--muted);
  text-align: center;
}

.detail-preview {
  border-inline-start: 1px solid var(--line);
  min-width: 0;
}

.detail-preview-toolbar {
  flex-wrap: wrap;
}

.preview-address {
  display: flex;
  flex: 1 1 80px;
  min-width: 0;
  align-items: center;
  gap: 6px;
  padding: 5px 8px;
  border: 1px solid var(--line);
  border-radius: 7px;
  font-size: 12px;
}

.preview-address span:last-child {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.detail-preview-actions,
.preview-switch {
  display: flex;
  align-items: center;
  gap: 3px;
}

.detail-preview-actions {
  margin-inline-start: auto;
}

.preview-switch {
  padding: 2px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--slot);
}

.preview-control {
  display: grid;
  width: 28px;
  height: 26px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.preview-control:disabled {
  opacity: 0.45;
  cursor: default;
}

.preview-control:hover:not(:disabled) {
  background: var(--soft);
  color: var(--ink);
}

.preview-control[aria-pressed='true'] {
  background: var(--white);
  box-shadow: 0 1px 2px #18181b12;
  color: var(--ink);
}

.preview-scale {
  min-width: 32px;
  color: var(--ink);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  text-align: center;
}

.preview-empty {
  height: 100%;
}

@media (max-width: 760px) {
  .detail-panels.with-preview {
    height: auto;
    grid-template-columns: minmax(0, 1fr);
  }

  .with-preview .detail-chat {
    height: clamp(320px, 66dvh, 550px);
  }

  .detail-preview {
    height: 430px;
    border-inline-start: 0;
    border-top: 1px solid var(--line);
    --preview-stage-padding: 10px;
  }

  .detail-history {
    padding-inline: 13px;
  }
}

@media (max-width: 440px) {
  .detail-preview-toolbar {
    padding-inline: 9px;
  }
}
</style>
