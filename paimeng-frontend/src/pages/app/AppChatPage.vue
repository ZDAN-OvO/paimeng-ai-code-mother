<template>
  <div id="appChatPage">
    <header class="workspace-header">
      <div class="work-identity">
        <button
          type="button"
          class="quiet-control panel-toggle"
          aria-controls="workspace-projects"
          :aria-expanded="projectsOpen"
          :aria-label="projectsToggleLabel"
          :title="projectsToggleLabel"
          @click="toggleProjects"
        >
          <svg
            viewBox="0 0 24 24"
            aria-hidden="true"
            fill="none"
            stroke="currentColor"
            stroke-width="1.7"
          >
            <rect x="3" y="4" width="18" height="16" rx="2" />
            <path d="M9 4v16" />
          </svg>
        </button>
        <RouterLink to="/" class="workspace-brand" aria-label="Paimeng 首页">
          <span aria-hidden="true">✱</span><span class="workspace-wordmark">Paimeng</span>
        </RouterLink>
        <h1 v-if="appInfo" class="app-name" :title="appInfo.appName">
          {{ appInfo.appName || '未命名应用' }}
        </h1>
        <span v-if="appInfo?.codeGenType" class="type-tag">{{
          formatCodeGenType(appInfo.codeGenType)
        }}</span>
      </div>
      <div class="workspace-actions">
        <button
          v-if="appInfo"
          type="button"
          class="quiet-control"
          aria-label="应用详情"
          @click="showAppDetail"
        >
          <InfoCircleOutlined /><span class="action-label">应用详情</span>
        </button>
        <button
          type="button"
          class="quiet-control"
          v-if="isOwner"
          aria-label="下载代码"
          :disabled="downloading"
          @click="downloadCode"
        >
          <DownloadOutlined /><span class="action-label">下载代码</span>
        </button>
        <a-dropdown
          v-if="isOwner && deployUrl && !deploying"
          :trigger="['click']"
          placement="bottomRight"
        >
          <button type="button" class="deploy-control deploy-status">
            <CheckOutlined aria-hidden="true" /> 已部署
          </button>
          <template #overlay>
            <a-menu>
              <a-menu-item key="open"
                ><a :href="deployUrl" target="_blank" rel="noopener noreferrer"
                  >打开发布网站</a
                ></a-menu-item
              >
              <a-menu-item key="copy"
                ><button class="deploy-menu-action" type="button" @click="copyDeployUrl">
                  复制链接
                </button></a-menu-item
              >
              <a-menu-item v-if="isOwner" key="redeploy"
                ><button
                  class="deploy-menu-action"
                  type="button"
                  :disabled="!canDeploy"
                  @click="deployApp"
                >
                  重新部署
                </button></a-menu-item
              >
            </a-menu>
          </template>
        </a-dropdown>
        <button
          v-else-if="isOwner"
          type="button"
          class="deploy-control"
          :class="{ 'deploy-status': deploying }"
          :disabled="!canDeploy"
          :aria-busy="deploying"
          @click="deployApp"
        >
          <CloudUploadOutlined aria-hidden="true" /> {{ deploying ? '部署中…' : '部署' }}
        </button>
        <button
          v-if="previewUrl"
          type="button"
          class="quiet-control panel-toggle"
          aria-controls="workspace-preview"
          :aria-expanded="previewVisible"
          :aria-label="previewToggleLabel"
          :title="previewToggleLabel"
          @click="togglePreview"
        >
          <svg
            viewBox="0 0 24 24"
            aria-hidden="true"
            fill="none"
            stroke="currentColor"
            stroke-width="1.7"
          >
            <rect x="3" y="4" width="18" height="16" rx="2" />
            <path d="M15 4v16" />
          </svg>
        </button>
      </div>
    </header>

    <div
      ref="workspaceGrid"
      class="workspace-grid"
      :class="{ 'is-dragging': activePanelResize, 'has-preview': previewVisible }"
      :style="workspaceColumns"
    >
      <aside
        v-show="projectsOpen"
        id="workspace-projects"
        class="project-sidebar"
        aria-label="我的作品"
      >
        <div class="panel-heading"><h2>我的作品</h2></div>
        <div class="project-list">
          <p v-if="!accountId" class="workspace-status">登录后即可查看自己的作品。</p>
          <p
            v-else-if="projectsLoading && !sidebarProjects.length"
            class="workspace-status"
            role="status"
          >
            正在加载作品…
          </p>
          <p v-else-if="!projectsError && !sidebarProjects.length" class="workspace-status">
            还没有作品。<RouterLink to="/">新建作品</RouterLink>
          </p>
          <RouterLink
            v-for="project in sidebarProjects"
            :key="project.id"
            class="project-link"
            :to="{ name: '应用对话', params: { id: String(project.id) } }"
            :aria-current="String(project.id) === appId ? 'page' : undefined"
          >
            <strong>{{ project.appName || '未命名应用' }}</strong>
            <span>{{ formatCodeGenType(project.codeGenType) }}</span>
          </RouterLink>
          <p v-if="projectsError" class="workspace-status" role="status">作品列表加载失败。</p>
          <button
            v-if="projectsError || moreProjects"
            class="creation-chip project-more"
            type="button"
            :disabled="projectsLoading"
            @click="loadMoreProjects"
          >
            {{ projectsLoading ? '正在加载…' : projectsError ? '重试' : '加载更多' }}
          </button>
        </div>
      </aside>
      <div
        v-if="projectsOpen"
        class="splitter"
        role="separator"
        tabindex="0"
        aria-label="调整作品侧栏宽度"
        aria-orientation="vertical"
        aria-controls="workspace-projects"
        :aria-valuemin="MIN_PROJECTS_WIDTH"
        :aria-valuemax="maxProjectsWidth"
        :aria-valuenow="currentProjectsWidth"
        @keydown="resizeWithKeyboard($event, 'projects')"
        @pointerdown="startResize($event, 'projects')"
        @pointermove="moveResize"
        @pointerup="stopResize"
        @pointercancel="stopResize"
        @lostpointercapture="stopResize"
      />

      <section v-if="appInfo" id="workspace-chat" class="chat-section" aria-labelledby="chat-title">
        <div class="panel-heading chat-heading">
          <h2 id="chat-title">对话</h2>
          <span class="preview-status" role="status">{{ previewStatus }}</span>
        </div>
        <div v-if="isOwner && (versionedApp || sourceStatusError)" class="workspace-version-summary">
          <template v-if="versionedApp && sourceStatus">
            <span :title="sourceStatus.draftCommitId || undefined">
              草稿 {{ sourceStatus.draftCommitId?.slice(0, 12) || '尚未保存' }}
              <template v-if="sourceStatus.draftDirty"> · 有未提交改动</template>
            </span>
            <span :title="publishedVersion?.commitId">
              上线 {{ publishedVersion?.commitId.slice(0, 12) || (deployUrl ? '原发布站点' : '尚未发布') }}
            </span>
          </template>
          <template v-if="sourceStatusError">
            <span role="status">版本状态暂时无法加载。</span>
            <button class="creation-chip" type="button" @click="retrySourceStatus">重试</button>
          </template>
          <button
            v-if="latestHistoryPreview && !alternatePreview"
            class="creation-chip"
            type="button"
            @click="openLatestHistoryPreview"
          >
            查看上次历史预览
          </button>
        </div>
        <div ref="messagesContainer" class="messages-container">
          <div v-if="hasMoreHistory" class="history-control">
            <button
              type="button"
              class="creation-chip"
              :disabled="loadingHistory"
              @click="loadMoreHistory"
            >
              {{ loadingHistory ? '正在加载…' : '加载更多历史消息' }}
            </button>
          </div>
          <ChatHistoryMessages
            :messages="messages"
            :restricted="!isOwner"
            @update:process-open="setProcessOpen"
          />
          <div
            v-if="
              (previewUrl || versionedApp) &&
              isOwner &&
              !isChatBusy &&
              messages.length &&
              !latestMessage?.error
            "
            class="followups"
          >
            <div v-if="!versionedApp" class="preview-status"><CheckOutlined /> 预览已就绪</div>
            <button
              v-for="suggestion in workspaceSuggestions"
              :key="suggestion"
              type="button"
              class="creation-chip"
              :disabled="!!userInput.trim()"
              @click="useSuggestion(suggestion)"
            >
              <PlusOutlined aria-hidden="true" /> {{ suggestion }}
            </button>
          </div>
          <p v-if="historyError" class="workspace-status" role="status">
            对话加载失败。
            <button class="creation-chip" type="button" @click="retryHistory">重试</button>
          </p>
          <p v-else-if="!isOwner && !messages.length && !loadingHistory" class="workspace-status">
            暂无对话。
          </p>
          <button
            v-if="canStartInitial && !isChatBusy && !confirmationRequired"
            type="button"
            class="creation-chip conversation-action"
            @click="startInitial"
          >
            开始生成
          </button>
        </div>

        <a-alert
          v-if="isOwner && selectedElementInfo"
          class="selected-element-alert"
          type="info"
          closable
          @close="clearSelectedElement"
        >
          <template #message>
            <div class="selected-element-info">
              <div class="element-header">
                <span class="element-tag">
                  选中元素：{{ selectedElementInfo.tagName.toLowerCase() }}
                </span>
                <span v-if="selectedElementInfo.id" class="element-id">
                  #{{ selectedElementInfo.id }}
                </span>
                <span v-if="selectedElementInfo.className" class="element-class">
                  .{{ selectedElementInfo.className.split(' ').join('.') }}
                </span>
              </div>
              <div class="element-details">
                <div v-if="selectedElementInfo.textContent" class="element-item">
                  内容: {{ selectedElementInfo.textContent.substring(0, 50) }}
                  {{ selectedElementInfo.textContent.length > 50 ? '...' : '' }}
                </div>
                <div v-if="selectedElementInfo.pagePath" class="element-item">
                  页面路径: {{ selectedElementInfo.pagePath }}
                </div>
                <div class="element-item">
                  选择器:
                  <code class="element-selector-code">{{ selectedElementInfo.selector }}</code>
                </div>
              </div>
            </div>
          </template>
        </a-alert>

        <form v-if="isOwner" class="composer-area" @submit.prevent="sendMessage">
          <div v-if="confirmationRequired" class="submission-status" role="status">
            <span>上一条消息待确认。可以继续编辑草稿。</span>
            <button
              type="button"
              class="creation-chip"
              :disabled="isChatBusy"
              @click="retryPending"
            >
              确认上一条消息
            </button>
          </div>
          <div class="creation-composer chat-composer">
            <ImageAttachmentStrip :images="images" @remove="removeImage" @retry="retryImage" />
            <textarea
              ref="chatInput"
              v-model="userInput"
              aria-label="对话输入"
              :placeholder="getInputPlaceholder()"
              :maxlength="1000"
              @keydown="handleChatKey"
              @paste="pasteImages($event, isOwner)"
            />
            <div class="composer-controls">
              <div class="composer-tools">
                <input
                  ref="fileInput"
                  type="file"
                  :accept="IMAGE_ACCEPT"
                  multiple
                  hidden
                  @change="onImagesSelected"
                />
                <button
                  type="button"
                  class="image-picker"
                  aria-label="添加图片"
                  @click="fileInput?.click()"
                >
                  <PlusOutlined aria-hidden="true" />
                </button>
                <span class="shortcut">{{
                  isGenerating ? '可编辑下一条消息' : '回车发送 · ⇧↵ 换行'
                }}</span>
              </div>
              <button
                v-if="isGenerating"
                class="creation-send stop-generation"
                type="button"
                :disabled="!isOwner || liveTask?.phase === 'committing' || liveTask?.cancelling"
                :aria-busy="liveTask?.cancelling"
                :aria-label="stopLabel"
                :title="stopLabel"
                @click="stopGeneration"
              >
                <span class="stop-square" aria-hidden="true" />
              </button>
              <button
                v-else
                class="creation-send"
                type="submit"
                aria-label="发送消息"
                :disabled="isChatBusy || confirmationRequired || imagesUploading || imagesFailed"
              >
                <ArrowUpOutlined aria-hidden="true" />
              </button>
            </div>
          </div>
        </form>
      </section>

      <section v-else class="workspace-empty">
        <template v-if="!accountId">
          <h1>登录后进入工作区</h1>
          <RouterLink class="creation-chip" to="/user/login">去登录</RouterLink>
        </template>
        <template v-else-if="workspaceError">
          <h1>{{ workspaceError }}</h1>
          <button
            v-if="workspaceRetryable"
            class="creation-chip"
            type="button"
            @click="retryWorkspace"
          >
            重试
          </button>
        </template>
        <p v-else-if="appId" role="status">正在加载作品…</p>
        <h1 v-else>从左侧选择作品</h1>
      </section>

      <div
        v-if="previewVisible"
        class="splitter"
        role="separator"
        tabindex="0"
        aria-label="调整对话区宽度"
        aria-orientation="vertical"
        aria-controls="workspace-chat"
        :aria-valuemin="MIN_CHAT_WIDTH"
        :aria-valuemax="maxChatWidth"
        :aria-valuenow="currentChatWidth"
        @keydown="resizeWithKeyboard($event, 'chat')"
        @pointerdown="startResize($event, 'chat')"
        @pointermove="moveResize"
        @pointerup="stopResize"
        @pointercancel="stopResize"
        @lostpointercapture="stopResize"
      />

      <section
        v-if="previewVisible"
        id="workspace-preview"
        class="preview-section"
        aria-labelledby="preview-title"
      >
        <WorkspacePreview :viewport="phonePreview ? 'phone' : 'desktop'">
          <template #toolbar>
            <div class="panel-heading preview-toolbar">
              <h2 id="preview-title">预览</h2>
              <div class="preview-address" :title="previewAddress">
                <LinkOutlined /><span>{{ previewAddress || '等待预览' }}</span>
              </div>
              <div class="preview-actions">
                <button
                  v-if="canEditPreview"
                  type="button"
                  class="quiet-control edit-control"
                  :aria-label="editLabel"
                  :aria-pressed="isEditMode"
                  :title="editLabel"
                  @click="toggleEditMode"
                >
                  <EditOutlined /><span>{{ editLabel }}</span>
                </button>
                <div class="viewport-switch" aria-label="预览尺寸">
                  <button
                    type="button"
                    class="icon-control"
                    title="桌面预览"
                    aria-label="桌面预览"
                    :aria-pressed="!phonePreview"
                    @click="phonePreview = false"
                  >
                    <DesktopOutlined />
                  </button>
                  <button
                    type="button"
                    class="icon-control"
                    title="手机预览"
                    aria-label="手机预览"
                    :aria-pressed="phonePreview"
                    @click="phonePreview = true"
                  >
                    <MobileOutlined />
                  </button>
                </div>
                <button
                  type="button"
                  class="icon-control"
                  title="刷新预览"
                  aria-label="刷新预览"
                  @click="refreshPreview"
                >
                  <ReloadOutlined />
                </button>
                <button
                  type="button"
                  class="icon-control"
                  title="新窗口打开"
                  aria-label="新窗口打开"
                  @click="openInNewTab"
                >
                  <ExportOutlined />
                </button>
              </div>
            </div>
            <div v-if="selectedArtifact" class="workspace-version-summary preview-version">
              <span :title="selectedArtifact.commitId">
                {{ previewVersionLabel }} · {{ selectedArtifact.commitId.slice(0, 12) }}
              </span>
              <button
                v-if="alternatePreview"
                class="creation-chip"
                type="button"
                @click="returnToCurrentPreview"
              >
                返回当前预览
              </button>
            </div>
            <div v-else-if="migratedPreviewUrl" class="workspace-version-summary preview-version">
              <span>迁入预览 · 只读</span>
            </div>
          </template>
          <iframe
            :key="previewKey"
            ref="previewFrame"
            :src="previewUrl"
            title="网站预览"
            referrerpolicy="no-referrer"
            @load="onIframeLoad"
          />
        </WorkspacePreview>
      </section>
    </div>

    <AppDetailModal
      v-model:open="appDetailVisible"
      :app="appInfo"
      :show-actions="isOwner"
      @edit="editApp"
      @delete="deleteApp"
    />

    <DeployConfirmationModal
      v-if="deployConfirmation"
      :confirmation="deployConfirmation"
      @close="closeDeployConfirmation"
      @reopen="reopenConfirmationPreview"
      @retry="requestDeployConfirmation"
      @publish="publishConfirmedDeployment"
    />

    <div v-if="showDeployNotice" class="deployment-notice">
      <span class="notice-icon" aria-hidden="true"><CheckOutlined /></span>
      <div role="status">
        <strong>部署成功</strong>
        <p>{{ appInfo?.appName || '网站' }}已发布。</p>
      </div>
      <button
        type="button"
        class="icon-control"
        aria-label="关闭部署提示"
        @click="dismissDeployNotice"
      >
        <CloseOutlined />
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, shallowRef, onMounted, nextTick, onUnmounted, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import { isAxiosError } from 'axios'
import { useLoginUserStore } from '@/stores/loginUser'
import {
  getAppVoById,
  listMyAppVoByPage,
  deployApp as deployAppApi,
  deleteApp as deleteAppApi,
} from '@/api/appController'
import { listAppChatHistory } from '@/api/chatHistoryController'
import { getAppSourceStatus } from '@/api/appSourceController'
import {
  buildTaskEventsUrl,
  cancelChatTask,
  createChatTask,
  getActiveChatTask,
} from '@/api/appTaskController'
import { CodeGenTypeEnum, formatCodeGenType } from '@/utils/codeGenTypes'
import request from '@/request'

import AppDetailModal from '@/components/AppDetailModal.vue'
import DeployConfirmationModal from '@/components/DeployConfirmationModal.vue'
import ChatHistoryMessages, { type ChatHistoryMessage } from '@/components/ChatHistoryMessages.vue'
import ImageAttachmentStrip from '@/components/ImageAttachmentStrip.vue'
import WorkspacePreview from '@/components/WorkspacePreview.vue'
import {
  IMAGE_ACCEPT,
  MAX_IMAGES,
  readAttachment,
  sameImageOrder,
  useImageAttachments,
} from '@/composables/useImageAttachments'
import {
  applyProcessStatus,
  buildProcessFold,
  getProcessMessageContent,
  sameProcessRecord,
} from '@/utils/processFold'
import {
  getDeployBaseUrl,
  getDeployUrl,
  getLegacyDeliveryPreviewUrl,
  getStaticPreviewUrl,
  getVersionedPreviewUrl,
} from '@/config/env'
import { VisualEditor, type ElementInfo } from '@/utils/visualEditor'
import {
  useVersionedDeployment,
  type AlternatePreview,
  type ArtifactPreview,
} from '@/composables/useVersionedDeployment'

import {
  CloudUploadOutlined,
  ArrowUpOutlined,
  ExportOutlined,
  InfoCircleOutlined,
  DownloadOutlined,
  EditOutlined,
  CheckOutlined,
  CloseOutlined,
  DesktopOutlined,
  LinkOutlined,
  MobileOutlined,
  PlusOutlined,
  ReloadOutlined,
} from '@ant-design/icons-vue'

const route = useRoute()
const router = useRouter()
const loginUserStore = useLoginUserStore()

interface ChatPage {
  appId: string
  signal: AbortSignal
}

type HistoryCursor = { lastCreateTime: string; lastId: string }

interface Message extends ChatHistoryMessage {
  taskId?: string
  historyPoint?: HistoryCursor
  processRecord?: API.AgentProcessRecord | null
  manualProcessOpen?: boolean
  buildResult?: API.ChatTaskTerminalEvent['buildResult']
}

interface TaskSession {
  id: string
  running: boolean
  phase: 'running' | 'committing'
  cancelling: boolean
  startedAt: number
  processItems: API.AgentProcessItem[]
  historyAnchor?: HistoryCursor
  summaryStarted: boolean
  needsReplay: boolean
  terminalError?: string
  lastEventId?: string
  optimisticUser?: Message
  assistant: Message
  needsUserHistory: boolean
  awaitingInitialImages: boolean
}

interface Draft {
  content: string
  orderedImageIds: string[]
  requestId: string
  attachments: API.ChatImageAttachment[]
}

const HISTORY_PAGE_SIZE = 10
const TASK_RECOVERY_DELAY = 2000
const CANCEL_CONFIRM_DELAY = 5000
const CANCEL_READ_TIMEOUT = 5000
const DEFAULT_PROCESS_TITLE = '正在生成网站'
const MIN_CHAT_WIDTH = 280
const MIN_PROJECTS_WIDTH = 144
const MIN_PREVIEW_WIDTH = 290
const NARROW_WIDTH = 760
const PROJECTS_PAGE_SIZE = 16
const suggestions = ['补充联系信息', '调整为深色主题']
const appInfo = ref<API.AppVO>()
const appId = ref('')
const historyMessages = ref<Message[]>([])
const liveTask = ref<TaskSession>()
const tasksAwaitingHistory = ref<TaskSession[]>([])
const userInput = ref('')
const chatInput = ref<HTMLTextAreaElement>()
const fileInput = ref<HTMLInputElement>()
const {
  images,
  readyAttachments,
  readyImageIds,
  hasUploading: imagesUploading,
  hasError: imagesFailed,
  addFiles,
  paste: pasteImages,
  remove: removeImage,
  retry: retryImage,
  clear: clearImages,
  snapshotReady,
  restoreReady,
} = useImageAttachments((text) => message.warning(text))

function onImagesSelected(event: Event) {
  const input = event.target as HTMLInputElement
  if (input.files && isOwner.value) addFiles(input.files)
  input.value = ''
}
const checkingTask = ref(false)
const submitting = ref(false)
const isGenerating = computed(() => liveTask.value?.running ?? false)
const stopLabel = computed(() => {
  if (liveTask.value?.phase === 'committing') return '正在交付，无法停止'
  return liveTask.value?.cancelling ? '正在停止生成' : '停止生成'
})
const isChatBusy = computed(() => checkingTask.value || submitting.value || isGenerating.value)
const messages = computed(() => {
  const active = liveTask.value
  const tasks = active ? [...tasksAwaitingHistory.value, active] : tasksAwaitingHistory.value
  // 历史可能先于 SSE 终态写入，交接前保持同一任务只有一个助手气泡。
  const pendingIds = new Set(tasks.map((task) => task.id))
  const history = historyMessages.value.filter(
    (entry) => entry.type !== 'ai' || !entry.taskId || !pendingIds.has(entry.taskId),
  )
  return [
    ...history,
    ...tasks.flatMap(({ optimisticUser, assistant }) =>
      optimisticUser ? [optimisticUser, assistant] : [assistant],
    ),
  ]
})
const messagesContainer = ref<HTMLElement>()
const latestMessage = computed(() => messages.value[messages.value.length - 1])

const loadingHistory = ref(false)
const hasMoreHistory = ref(false)
let historyCursor: HistoryCursor | undefined
let historyRequest = 0
let pageController: AbortController | undefined
let eventSource: EventSource | undefined
let recoveryTimer: ReturnType<typeof setTimeout> | undefined
let cancelTimer: ReturnType<typeof setTimeout> | undefined
let pendingDraft: SubmittedDraft | undefined
interface SubmittedDraft extends Draft {
  revision: number
}
interface ProjectDraft {
  text: string
  images: ReturnType<typeof snapshotReady>
  revision: number
  pending?: SubmittedDraft
  confirmationRequired: boolean
  previewOpen: boolean
}
const drafts = new Map<string, ProjectDraft>()
let draftAccount = ''
let draftRevision = 0
const confirmationRequired = ref(false)
const canStartInitial = ref(false)
const historyError = ref(false)
let historyRetryMore = false
const workspaceError = ref('')
const workspaceRetryable = ref(false)
const accountId = computed(() => String(loginUserStore.loginUser.id ?? ''))
const projectRecords = ref<API.AppVO[]>([])
const projectsLoading = ref(false)
const projectsError = ref(false)
const moreProjects = ref(false)
let projectsPage = 1
let projectsController: AbortController | undefined

const sidebarProjects = computed(() => {
  const current = appInfo.value
  if (
    isOwner.value &&
    current &&
    !projectRecords.value.some(({ id }) => String(id) === appId.value)
  ) {
    return [current, ...projectRecords.value]
  }
  return projectRecords.value
})

async function loadMoreProjects() {
  const controller = projectsController
  if (!controller || projectsLoading.value) return
  projectsLoading.value = true
  projectsError.value = false
  try {
    const { data } = await listMyAppVoByPage(
      {
        pageNum: projectsPage,
        pageSize: PROJECTS_PAGE_SIZE,
        sortField: 'createTime',
        sortOrder: 'desc',
      },
      { signal: controller.signal },
    )
    if (controller.signal.aborted) return
    if (data.code !== 0 || !data.data) throw new Error(data.message)
    const records = (data.data.records ?? []).filter(({ id }) => id != null)
    const projectsById = new Map(
      projectRecords.value.map((project) => [String(project.id), project]),
    )
    for (const project of records) projectsById.set(String(project.id), project)
    projectRecords.value = [...projectsById.values()]
    moreProjects.value =
      data.data.totalRow == null
        ? records.length === PROJECTS_PAGE_SIZE
        : records.length > 0 && projectsPage * PROJECTS_PAGE_SIZE < data.data.totalRow
    projectsPage++
  } catch {
    if (!controller.signal.aborted) projectsError.value = true
  } finally {
    if (!controller.signal.aborted) projectsLoading.value = false
  }
}

// 预览相关
let previewRequest = 0
let activeTaskRequest = 0
let historyPreviewRevision = 0
const seenHistoryBuilds = new Set<string>()
const legacyPreviewUrl = ref('')
const sourceStatus = shallowRef<API.AppSourceStatus>()
const sourceStatusError = ref(false)
const versionedApp = computed(
  () => sourceStatus.value?.versioned ?? (appInfo.value?.sourceVersioned === true),
)
const currentArtifact = computed(() => {
  const item = sourceStatus.value?.delivery?.preview
  return item ? readArtifactPreview(item, item.url) : undefined
})
const latestHistoryPreview = shallowRef<AlternatePreview>()
const alternatePreview = shallowRef<AlternatePreview>()
const selectedArtifact = computed(() => alternatePreview.value?.target ?? currentArtifact.value)
const migratedPreviewUrl = computed(() => {
  const status = sourceStatus.value
  const legacy = status?.delivery?.legacyPreview
  if (!isOwner.value || !status?.versioned || status.delivery?.preview || !legacy) return ''
  if (!legacy.expiresAt || !previewAvailable(legacy)) return ''
  return getLegacyDeliveryPreviewUrl(legacy.url, status.appId)
})
const previewUrl = computed(() =>
  versionedApp.value
    ? selectedArtifact.value?.url ?? migratedPreviewUrl.value
    : legacyPreviewUrl.value,
)
const previewVersionLabel = computed(() => {
  if (alternatePreview.value?.kind === 'history') return '历史预览 · 只读'
  if (alternatePreview.value) return '原确认版本 · 只读'
  return sourceStatus.value?.delivery?.preview?.stale || latestBuildFailed.value
    ? '沿用旧预览'
    : '当前预览'
})
const latestBuildFailed = computed(() => sourceStatus.value?.latestBuild?.status === 'failed')
const previewStatus = computed(() => {
  if (!isOwner.value) return '只读'
  if (alternatePreview.value) return previewVersionLabel.value
  if (latestBuildFailed.value) {
    return currentArtifact.value || migratedPreviewUrl.value
      ? '最近构建失败，沿用旧预览'
      : '最近构建失败，暂无可用预览'
  }
  if (migratedPreviewUrl.value) return '迁入预览 · 只读'
  if (sourceStatus.value?.delivery?.preview?.stale && currentArtifact.value) return '沿用旧预览'
  if (versionedApp.value && sourceStatus.value?.delivery?.preview && !previewUrl.value) {
    return '预览地址不可用'
  }
  return previewUrl.value ? '预览已就绪' : '等待预览'
})
const workspaceSuggestions = computed(() =>
  versionedApp.value
    ? [...(currentArtifact.value ? suggestions : []), '查看源码版本历史']
    : suggestions,
)
const previewFrame = shallowRef<HTMLIFrameElement | null>(null)
const previewKey = ref(0)
const previewAddress = computed(() => {
  if (!previewUrl.value) return ''
  const url = new URL(previewUrl.value, window.location.origin)
  return selectedArtifact.value || previewUrl.value !== migratedPreviewUrl.value
    ? url.host + url.pathname
    : url.host
})
const phonePreview = ref(false)
const projectsOpen = ref(true)
const previewOpen = ref(true)
const previewVisible = computed(() => Boolean(previewUrl.value) && previewOpen.value)
const projectsToggleLabel = computed(() => (projectsOpen.value ? '收起作品列表' : '展开作品列表'))
const previewToggleLabel = computed(() => (previewVisible.value ? '收起预览' : '展开预览'))
const workspaceGrid = ref<HTMLElement>()
const workspaceWidth = ref(0)
const projectsWidth = ref<number>()
const chatWidth = ref<number>()
type ResizablePanel = 'projects' | 'chat'
const activePanelResize = ref<ResizablePanel>()
let activePointer: { id: number; x: number; width: number } | undefined
let workspaceObserver: ResizeObserver | undefined

const maxProjectsWidth = computed(() =>
  Math.max(
    MIN_PROJECTS_WIDTH,
    Math.min(
      400,
      workspaceWidth.value -
        MIN_CHAT_WIDTH -
        1 -
        (previewVisible.value ? MIN_PREVIEW_WIDTH + 1 : 0),
    ),
  ),
)
const currentProjectsWidth = computed(() =>
  Math.min(
    maxProjectsWidth.value,
    projectsWidth.value ?? Math.round(Math.max(164, Math.min(workspaceWidth.value * 0.15, 224))),
  ),
)
const maxChatWidth = computed(() =>
  Math.max(
    MIN_CHAT_WIDTH,
    workspaceWidth.value -
      MIN_PREVIEW_WIDTH -
      1 -
      (projectsOpen.value ? currentProjectsWidth.value + 1 : 0),
  ),
)
const currentChatWidth = computed(() => {
  const defaultWidth =
    workspaceWidth.value <= 1000 ? 320 : Math.max(300, Math.min(workspaceWidth.value * 0.28, 420))
  return Math.min(maxChatWidth.value, chatWidth.value ?? Math.round(defaultWidth))
})
const workspaceColumns = computed(() => ({
  '--projects-columns': projectsOpen.value ? currentProjectsWidth.value + 'px 1px' : '',
  '--conversation-columns': previewVisible.value
    ? currentChatWidth.value + 'px 1px minmax(0, 1fr)'
    : 'minmax(0, 1fr)',
}))

// 部署相关
const deploying = ref(false)
const deployUrl = ref('')
const publishedVersion = shallowRef<API.AppPublication>()
let publicationRevision = 0
const {
  deployConfirmation,
  openDeployConfirmation,
  requestDeployConfirmation,
  publishConfirmedDeployment,
  closeDeployConfirmation,
  resetDeployConfirmation,
} = useVersionedDeployment((publication) => {
  publicationRevision++
  publishedVersion.value = publication
  deployUrl.value = getPublishedVersionUrl(publication.url)
  notifyDeploymentSucceeded()
  if (!deployUrl.value) message.warning('已发布，但发布地址不可用')
})
const showDeployNotice = ref(false)
let deployNoticeTimer: ReturnType<typeof setTimeout> | undefined

// 下载相关
const downloading = ref(false)

// 可视化编辑相关
const editState = ref<'idle' | 'starting' | 'editing'>('idle')
const isEditMode = computed(() => editState.value === 'editing')
const editLabel = computed(() =>
  isEditMode.value ? '退出编辑' : editState.value === 'starting' ? '取消开启' : '编辑模式',
)
const selectedElementInfo = ref<ElementInfo | null>(null)
watch(
  [userInput, () => images.value.map(({ key }) => key), selectedElementInfo],
  () => draftRevision++,
  { flush: 'sync' },
)
const visualEditor = new VisualEditor({
  onElementSelected: (elementInfo: ElementInfo) => {
    selectedElementInfo.value = elementInfo
  },
  onSelectionCleared: () => {
    selectedElementInfo.value = null
  },
  onEditStateChange: (state) => {
    editState.value = state
    if (state === 'idle') selectedElementInfo.value = null
  },
  onEditTimeout: () => message.warning('预览未能开启编辑，请刷新后重试'),
})

// 权限相关
const isOwner = computed(() => {
  const ownerId = appInfo.value?.userId
  const loginId = loginUserStore.loginUser.id
  return ownerId != null && loginId != null && String(ownerId) === String(loginId)
})

const isAdmin = computed(() => {
  return loginUserStore.loginUser.userRole === 'admin'
})
const canEditPreview = computed(
  () =>
    isOwner.value &&
    previewVisible.value &&
    !alternatePreview.value &&
    (!versionedApp.value || Boolean(currentArtifact.value)),
)
const canDeploy = computed(
  () =>
    isOwner.value &&
    !deploying.value &&
    !deployConfirmation.value &&
    (versionedApp.value
      ? Boolean(selectedArtifact.value)
      : sourceStatus.value?.versioned === false &&
        Boolean(previewUrl.value || appInfo.value?.deployKey)),
)

watch(
  [previewUrl, alternatePreview],
  () => {
    visualEditor.disconnect()
    previewKey.value++
  },
  { flush: 'sync' },
)

// 应用详情相关
const appDetailVisible = ref(false)

// 显示应用详情
const showAppDetail = () => {
  appDetailVisible.value = true
}

function setProcessOpen(entry: Message, open: boolean) {
  entry.manualProcessOpen = open
  entry.processOpen = open
}

function visibleTaskError(content: string, error?: string) {
  return error && !content.includes(error) ? error : undefined
}

function isNewHistoryRow(point?: HistoryCursor, anchor?: HistoryCursor) {
  if (!point) return false
  if (!anchor) return true
  if (point.lastCreateTime !== anchor.lastCreateTime) {
    return point.lastCreateTime > anchor.lastCreateTime
  }
  // 历史 ID 可能超过 JS 安全整数范围，沿用游标的十进制字符串。
  return point.lastId.length === anchor.lastId.length
    ? point.lastId > anchor.lastId
    : point.lastId.length > anchor.lastId.length
}

function reconcileFinishedTasks(incoming: Message[], more: boolean) {
  if (!tasksAwaitingHistory.value.length) return
  const assistants = historyMessages.value.filter((row) => row.type === 'ai')
  const tasks = tasksAwaitingHistory.value
  tasksAwaitingHistory.value = tasks.filter((task) => {
    let saved = assistants.find((row) => row.taskId === task.id)
    if (!saved) {
      if (more) return true
      const candidates = incoming.filter(
        (row) => row.type === 'ai' && isNewHistoryRow(row.historyPoint, task.historyAnchor),
      )
      if (!candidates.length || candidates.some((row) => row.taskId)) return true

      // 旧接口只有在新记录与 SSE 权威过程唯一对应时，才继承当前页面的展示状态。
      const record = task.assistant.processRecord
      if (record) {
        const matches = candidates.filter((row) => sameProcessRecord(record, row.processRecord))
        const shared = tasks.some(
          (other) => other !== task && sameProcessRecord(record, other.assistant.processRecord),
        )
        if (matches.length === 1 && !shared) {
          saved = assistants.find((row) => row.key === matches[0]!.key)
        }
      }
    }
    if (saved) {
      saved.manualProcessOpen = task.assistant.manualProcessOpen
      saved.processOpen = saved.manualProcessOpen ?? saved.process?.outcome === 'failed'
      saved.error = visibleTaskError(saved.content, task.terminalError)
    }
    return false
  })
}

// 分页游标原样回传，保留同一秒内的排序。
async function loadChatHistory(
  page: ChatPage,
  {
    more = false,
    onlyUserTail = false,
    timeout,
  }: { more?: boolean; onlyUserTail?: boolean; timeout?: number } = {},
) {
  if (page.signal.aborted || (more && (loadingHistory.value || !historyCursor))) return false
  historyError.value = false
  const requestNumber = ++historyRequest
  loadingHistory.value = true
  try {
    const res = await listAppChatHistory(
      { appId: page.appId, pageSize: HISTORY_PAGE_SIZE, ...(more ? historyCursor : {}) },
      { signal: page.signal, timeout },
    )
    if (page.signal.aborted || requestNumber !== historyRequest) return false
    if (res.data.code !== 0 || !res.data.data) {
      throw new Error(res.data.message || '加载对话历史失败')
    }

    const records = res.data.data.records ?? []
    // 活跃任务只补已落库的用户消息，助手结果由终态统一对齐。
    if (onlyUserTail && records[0]?.messageType !== 'user') return true
    const previous = new Map(historyMessages.value.map((row) => [row.key, row]))
    const incoming = records
      .map<Message>((chat, index) => {
        const key = `history:${chat.id ?? `${chat.createTime}:${index}`}`
        const saved = previous.get(key)
        const content = getProcessMessageContent(chat.message, chat.processRecord?.outcome)
        return {
          key,
          type: chat.messageType === 'user' ? 'user' : 'ai',
          content,
          attachments: chat.attachments,
          allowImageRequests: chat.userId != null && String(chat.userId) === accountId.value,
          taskId: chat.appId == null || chat.appId === page.appId ? chat.taskId : undefined,
          historyPoint:
            chat.createTime && chat.id
              ? { lastCreateTime: chat.createTime, lastId: String(chat.id) }
              : undefined,
          processRecord: chat.processRecord,
          process: buildProcessFold(chat.processRecord),
          processOpen: saved?.processOpen ?? false,
          manualProcessOpen: saved?.manualProcessOpen,
          error: visibleTaskError(content, saved?.error),
        }
      })
      .reverse()

    if (more) {
      historyMessages.value.unshift(...incoming)
    } else {
      const overlap = historyMessages.value.findIndex((chat) => chat.key === incoming[0]?.key)
      if (overlap > 0) {
        // 保留已经展开的更早历史和相应游标。
        historyMessages.value = [...historyMessages.value.slice(0, overlap), ...incoming]
        reconcileFinishedTasks(incoming, more)
        return true
      }
      historyMessages.value = incoming
    }
    reconcileFinishedTasks(incoming, more)
    historyCursor = incoming[0]?.historyPoint
    hasMoreHistory.value = Boolean(historyCursor && records.length === HISTORY_PAGE_SIZE)
    return true
  } catch (error) {
    if (!page.signal.aborted && requestNumber === historyRequest && !onlyUserTail) {
      console.error('加载对话历史失败：', error)
      historyError.value = true
      historyRetryMore = more
    }
    return false
  } finally {
    if (requestNumber === historyRequest && !page.signal.aborted) loadingHistory.value = false
  }
}

function loadMoreHistory() {
  const page = getCurrentPage()
  if (page) void loadChatHistory(page, { more: true })
}

function retryHistory() {
  const page = getCurrentPage()
  if (page) void loadChatHistory(page, { more: historyRetryMore })
}

function getCurrentPage(): ChatPage | undefined {
  if (pageController && appId.value) {
    return { appId: appId.value, signal: pageController.signal }
  }
}

async function readActiveTask(page: ChatPage, timeout?: number, recoverHistoryFor?: TaskSession) {
  const requestNumber = ++activeTaskRequest
  const historyRevision = historyPreviewRevision
  const res = await getActiveChatTask(page.appId, page.signal, timeout)
  if (res.data.code !== 0) throw new Error(res.data.message || '查询生成任务失败')
  const task = res.data.data ?? null
  if (
    recoverHistoryFor &&
    taskIsCurrent(page, recoverHistoryFor) &&
    task?.appId === page.appId &&
    task.historyPreview &&
    requestNumber === activeTaskRequest &&
    historyRevision === historyPreviewRevision
  ) {
    acceptHistoryPreview(page, task.historyPreview, true)
  }
  return task
}

function isRunning(task: { status?: API.ChatTaskStatus }) {
  const status = task.status?.toLowerCase()
  return status === 'running' || status === 'committing'
}

function isSuccessful(task: API.ActiveChatTask) {
  const status = task.status.toLowerCase()
  return task.resultCommitted && (status === 'succeeded' || status === 'success')
}

async function fetchAppInfo(page: ChatPage, initial?: Draft) {
  try {
    const res = await getAppVoById({ id: page.appId as unknown as number }, { signal: page.signal })
    if (page.signal.aborted) return
    if (res.data.code !== 0 || !res.data.data) throw new Error(res.data.message)
    if (String(res.data.data.userId) !== accountId.value && !isAdmin.value) {
      workspaceError.value = '你没有权限查看此作品的对话。'
      return
    }
    appInfo.value = res.data.data
    deployUrl.value =
      !versionedApp.value && res.data.data.deployKey ? getDeployUrl(res.data.data.deployKey) : ''
  } catch (error) {
    if (!page.signal.aborted) {
      workspaceError.value = '应用信息加载失败。'
      workspaceRetryable.value = true
      console.error('获取应用信息失败：', error)
    }
    return
  }

  try {
    if (!isOwner.value) {
      await loadChatHistory(page)
      void restorePreview(page)
      scrollToBottom(page)
      return
    }
    const firstTask = await readActiveTask(page)
    if (page.signal.aborted) return
    const loaded = await loadChatHistory(page)
    if (page.signal.aborted) return
    const latestTask = await readActiveTask(page)
    if (page.signal.aborted) return
    if (latestTask?.appId === page.appId && latestTask.historyPreview) {
      acceptHistoryPreview(page, latestTask.historyPreview, isRunning(latestTask))
    }

    if (latestTask?.resultCommitted && !isRunning(latestTask)) {
      await loadChatHistory(page)
      if (page.signal.aborted) return
    }
    void restorePreview(
      page,
      latestTask && isSuccessful(latestTask) ? latestTask.taskId : undefined,
    )

    if (latestTask && isRunning(latestTask)) {
      subscribeTaskStream(page, latestTask.taskId, latestTask)
    } else {
      canStartInitial.value =
        !latestTask &&
        !firstTask &&
        loaded &&
        historyMessages.value.length === 0 &&
        Boolean(appInfo.value.initPrompt || initial?.attachments.length)
      if (canStartInitial.value && initial) {
        await submitTask(page, { ...initial, content: appInfo.value.initPrompt ?? '' }, true)
      }
    }
    scrollToBottom(page)
  } catch {
    if (!page.signal.aborted) {
      console.error('查询生成任务失败')
      if (historyMessages.value.length === 0) await loadChatHistory(page)
      if (page.signal.aborted) return
      void restorePreview(page)
      message.error('查询生成任务失败，请重试')
    }
  }
}

function consumeInitialChat(page: ChatPage): Draft | undefined {
  const { initialChat, ...routeState } = window.history.state ?? {}
  if (!initialChat) return
  window.history.replaceState(routeState, '')
  if (initialChat.appId !== page.appId) return
  return initialDraft(page, '', initialChat.attachments)
}

function initialDraft(page: ChatPage, prompt: string, images?: unknown): Draft {
  const attachments: API.ChatImageAttachment[] = []
  if (Array.isArray(images)) {
    for (const value of images.slice(0, MAX_IMAGES)) {
      const image = readAttachment(value)
      if (image && !attachments.some(({ id }) => id === image.id)) attachments.push(image)
    }
  }
  return {
    content: prompt,
    requestId: 'init:' + page.appId,
    orderedImageIds: attachments.map(({ id }) => id),
    attachments,
  }
}

async function startInitial() {
  const page = getCurrentPage()
  if (
    page &&
    isOwner.value &&
    canStartInitial.value &&
    !isChatBusy.value &&
    !confirmationRequired.value
  ) {
    await submitTask(page, initialDraft(page, appInfo.value?.initPrompt ?? ''), true)
  }
}

function newRequestId() {
  if (crypto.randomUUID) return crypto.randomUUID()
  // 局域网 HTTP 等环境可能只开放 getRandomValues。
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('')
  return [
    hex.slice(0, 8),
    hex.slice(8, 12),
    hex.slice(12, 16),
    hex.slice(16, 20),
    hex.slice(20),
  ].join('-')
}

async function sendMessage() {
  const page = getCurrentPage()
  const draft = userInput.value.trim()
  if (!page || !isOwner.value || isChatBusy.value || confirmationRequired.value) return
  if (imagesUploading.value || imagesFailed.value) {
    message.warning(imagesUploading.value ? '请等待图片上传完成' : '请重试或移除上传失败的图片')
    return
  }
  const orderedImageIds = readyImageIds.value
  if (!draft && !orderedImageIds.length) return

  let content = draft
  const element = selectedElementInfo.value
  if (element) {
    if (content) content += '\n\n'
    content += '选中元素信息：'
    if (element.pagePath) content += '\n- 页面路径: ' + element.pagePath
    content += '\n- 标签: ' + element.tagName.toLowerCase() + '\n- 选择器: ' + element.selector
    if (element.textContent) content += '\n- 当前内容: ' + element.textContent.substring(0, 100)
  }

  if (
    pendingDraft?.content !== content ||
    !sameImageOrder(pendingDraft.orderedImageIds, orderedImageIds)
  ) {
    pendingDraft = {
      content,
      requestId: newRequestId(),
      orderedImageIds,
      attachments: readyAttachments.value,
      revision: draftRevision,
    }
  } else {
    pendingDraft.revision = draftRevision
  }
  await submitTask(page, pendingDraft)
}

async function retryPending() {
  const page = getCurrentPage()
  if (page && isOwner.value && !isChatBusy.value && pendingDraft && confirmationRequired.value) {
    await submitTask(page, pendingDraft)
  }
}

async function submitTask(page: ChatPage, draft: Draft, initial = false) {
  submitting.value = true
  const { content, requestId, orderedImageIds } = draft
  const submittingDraft =
    !initial && pendingDraft?.requestId === requestId ? pendingDraft : undefined
  const elementAtSubmit = selectedElementInfo.value
  if (submittingDraft) confirmationRequired.value = true
  try {
    const res = await createChatTask(
      {
        appId: page.appId,
        message: content,
        clientRequestId: requestId,
        ...(orderedImageIds.length ? { imageIds: orderedImageIds } : {}),
      },
      page.signal,
    )
    if (page.signal.aborted) return

    const result = res.data.data
    if (res.data.code !== 0) {
      if (submittingDraft) confirmationRequired.value = false
      throw new Error(res.data.message || '提交生成任务失败，请重试')
    }
    if (!result) throw new Error('服务器未返回任务结果')
    if (result.code === 'HISTORY_EXISTS' || result.code === 'TASK_EXISTS') {
      if (submittingDraft) confirmationRequired.value = false
      canStartInitial.value = false
      await loadChatHistory(page)
      void restorePreview(page)
      scrollToBottom(page)
      return
    }
    if (!result.taskId) {
      throw new Error('服务器未返回生成任务编号')
    }

    if (submittingDraft) confirmationRequired.value = false
    canStartInitial.value = false
    if (result.conflict) {
      message.info('该应用正在生成')
    } else if (submittingDraft) {
      pendingDraft = undefined
      if (
        draftRevision === submittingDraft.revision &&
        selectedElementInfo.value === elementAtSubmit
      ) {
        userInput.value = ''
        clearImages()
        if (elementAtSubmit) visualEditor.disableEditMode()
      }
    }

    if (result.status && !isRunning(result)) {
      await loadChatHistory(page)
      void restorePreview(
        page,
        ['succeeded', 'success'].includes(result.status) ? result.taskId : undefined,
      )
      scrollToBottom(page)
      return
    }
    subscribeTaskStream(
      page,
      result.taskId,
      result,
      !result.conflict && !result.reused ? draft : undefined,
    )
  } catch (error) {
    if (!page.signal.aborted) {
      message.error(error instanceof Error ? error.message : '提交生成任务失败，请重试')
    }
  } finally {
    if (!page.signal.aborted) submitting.value = false
  }
}

function closeTaskStream() {
  clearTimeout(recoveryTimer)
  recoveryTimer = undefined
  const source = eventSource
  eventSource = undefined
  source?.close()
}

function clearCancellation(task?: TaskSession) {
  clearTimeout(cancelTimer)
  cancelTimer = undefined
  if (task) task.cancelling = false
}

function setTaskPhase(task: TaskSession, status?: API.ChatTaskStatus) {
  if (status?.toLowerCase() === 'committing') {
    task.phase = 'committing'
    showLiveProcess(task, '正在交付网站')
  }
}

function showLiveProcess(task: TaskSession, title = DEFAULT_PROCESS_TITLE) {
  task.assistant.process = buildProcessFold(null, {
    items: task.processItems,
    title: task.phase === 'committing' ? '正在交付网站' : title,
  })
}

function subscribeTaskStream(
  page: ChatPage,
  taskId: string,
  snapshot?: { status?: API.ChatTaskStatus; startedAt?: string },
  accepted?: Draft,
) {
  if (page.signal.aborted || (liveTask.value?.id === taskId && liveTask.value.running)) return
  closeTaskStream()
  clearCancellation(liveTask.value)
  // 首轮没有导航附件时，后端仍可能用创建应用时保存的图片补齐。
  const awaitingInitialImages =
    accepted?.requestId === 'init:' + page.appId && !accepted.attachments.length
  liveTask.value = {
    id: taskId,
    running: true,
    phase: 'running',
    cancelling: false,
    startedAt: (snapshot?.startedAt && Date.parse(snapshot.startedAt)) || Date.now(),
    processItems: [],
    historyAnchor: historyMessages.value[historyMessages.value.length - 1]?.historyPoint,
    summaryStarted: false,
    needsReplay: false,
    needsUserHistory: !accepted || awaitingInitialImages || !!accepted.attachments.length,
    awaitingInitialImages,
    optimisticUser: accepted
      ? {
          key: 'task:' + taskId + ':user',
          type: 'user',
          content: accepted.content,
          attachments: accepted.attachments,
        }
      : undefined,
    assistant: { key: 'task:' + taskId + ':ai', type: 'ai', content: '', processOpen: true },
  }
  const task = liveTask.value
  setTaskPhase(task, snapshot?.status)
  showLiveProcess(task)
  connectTaskStream(page, task)
  scrollToBottom(page)
}

function isNewEventId(id: string, previous?: string) {
  const streamId = /^(\d+)-(\d+)$/
  const next = streamId.exec(id)
  if (!next) return false
  if (!previous) return true
  const last = streamId.exec(previous)!
  const time = BigInt(next[1]!) - BigInt(last[1]!)
  return time > 0n || (time === 0n && BigInt(next[2]!) > BigInt(last[2]!))
}

function taskIsCurrent(page: ChatPage, task: TaskSession) {
  return !page.signal.aborted && liveTask.value === task && task.running
}

async function syncTaskUser(page: ChatPage, task: TaskSession, timeout?: number) {
  const loaded = await loadChatHistory(page, { onlyUserTail: true, timeout })
  if (!loaded || !taskIsCurrent(page, task)) return loaded
  const latest = historyMessages.value[historyMessages.value.length - 1]
  const optimistic = task.optimisticUser
  if (latest?.type === 'user' && optimistic) {
    const expected = optimistic.attachments?.map(({ id }) => id) ?? []
    const actual = latest.attachments?.map(({ id }) => id) ?? []
    const matches = expected.length
      ? sameImageOrder(expected, actual)
      : latest.content === optimistic.content && (task.awaitingInitialImages || !actual.length)
    if (matches) {
      task.optimisticUser = undefined
    }
  }
  return loaded
}

function connectTaskStream(page: ChatPage, task: TaskSession) {
  const source = new EventSource(buildTaskEventsUrl(task.id, task.lastEventId), {
    withCredentials: true,
  })
  eventSource = source

  function listen<T extends { taskId: string; phase?: API.ChatTaskStatusEvent['phase'] }>(
    name: string,
    apply: (payload: T, id: string) => void,
  ) {
    source.addEventListener(name, (event: MessageEvent<string>) => {
      if (page.signal.aborted || eventSource !== source) return
      let payload: T
      try {
        payload = JSON.parse(event.data)
      } catch {
        // 解析异常可能含原始负载，其中可能有能力链接。
        console.error('解析生成任务事件失败')
        return
      }
      if (payload?.taskId !== task.id) return

      if (name === 'status' && payload.phase === 'resync_required') {
        // 回源提示可能使用合成 ID，须先于普通事件去重。
        closeTaskStream()
        const hadCursor = Boolean(task.lastEventId)
        task.lastEventId = undefined
        task.needsReplay = true
        if (hadCursor) void recoverTask(page, task)
        else scheduleTaskRecovery(page, task)
        return
      }

      if (!isNewEventId(event.lastEventId, task.lastEventId)) return
      task.lastEventId = event.lastEventId
      if (task.needsUserHistory && (name === 'message' || name === 'status')) {
        task.needsUserHistory = false
        void syncTaskUser(page, task).then(() => scrollToBottom(page))
      }
      apply(payload, event.lastEventId)
      scrollToBottom(page)
    })
  }

  listen<API.ChatTaskMessageEvent>('message', (payload) => {
    if (typeof payload.d !== 'string') return
    task.assistant.content += payload.d
    if (!task.summaryStarted && task.assistant.content.trim()) {
      task.summaryStarted = true
      if (task.assistant.manualProcessOpen === undefined) task.assistant.processOpen = false
    }
  })
  listen<API.ChatTaskStatusEvent>('status', (payload, id) => {
    if (payload.phase === 'committing') setTaskPhase(task, 'committing')
    else {
      const title = applyProcessStatus(task.processItems, payload, id)
      if (title) showLiveProcess(task, title)
    }
  })
  listen<API.SourceHistoryPreview & { taskId: string }>('history_preview', (payload) => {
    acceptHistoryPreview(page, payload, true)
  })
  const terminalEvents = {
    done: 'success',
    'business-error': 'failed',
    cancelled: 'cancelled',
  } as const
  for (const [event, status] of Object.entries(terminalEvents)) {
    listen<API.ChatTaskTerminalEvent>(event, (payload) => {
      if (payload.status === status) {
        void finishTask(page, task, {
          terminal: payload,
          previewTaskId: status === 'success' && !payload.chatOnly ? task.id : undefined,
          error:
            status === 'failed'
              ? payload.message?.trim() || (payload.content?.trim() ? undefined : '生成过程中出现错误')
              : undefined,
        })
      }
    })
  }

  source.onopen = () => {
    if (eventSource === source) {
      clearTimeout(recoveryTimer)
      recoveryTimer = undefined
    }
  }
  source.onerror = () => {
    if (eventSource !== source) return
    // 短暂断开先交给浏览器续接，持续断开再回源核对。
    scheduleTaskRecovery(page, task)
  }
}

function scheduleTaskRecovery(page: ChatPage, task: TaskSession) {
  if (recoveryTimer !== undefined) return
  recoveryTimer = setTimeout(() => {
    closeTaskStream()
    void recoverTask(page, task)
  }, TASK_RECOVERY_DELAY)
}

async function recoverTask(page: ChatPage, task: TaskSession) {
  if (!taskIsCurrent(page, task)) return
  try {
    const latest = await readActiveTask(page, undefined, task)
    if (!taskIsCurrent(page, task)) return
    const stillRunning = await applyTaskSnapshot(page, task, latest)
    if (!stillRunning || !taskIsCurrent(page, task)) return
    await syncTaskUser(page, task)
    if (!taskIsCurrent(page, task) || eventSource) return
    if (latest?.streamAvailable) {
      if (task.needsReplay) {
        task.assistant.content = ''
        task.processItems = []
        task.needsReplay = false
        showLiveProcess(task)
      }
      connectTaskStream(page, task)
    } else {
      scheduleTaskRecovery(page, task)
    }
  } catch {
    if (taskIsCurrent(page, task)) {
      console.error('恢复生成任务事件流失败')
      scheduleTaskRecovery(page, task)
    }
  }
}

async function applyTaskSnapshot(
  page: ChatPage,
  task: TaskSession,
  latest: API.ActiveChatTask | null,
  timeout?: number,
) {
  const current = latest?.appId === page.appId ? latest : null
  const sameTask = current?.taskId === task.id ? current : null
  if (sameTask && (isRunning(sameTask) || !sameTask.resultCommitted)) {
    setTaskPhase(task, sameTask.status)
    return true
  }
  let outcome: API.AgentProcessOutcome | undefined
  if (sameTask?.status === 'failed' || sameTask?.status === 'cancelled') {
    outcome = sameTask.status
  } else if (sameTask && isSuccessful(sameTask)) {
    outcome = 'success'
  }
  await finishTask(page, task, {
    previewTaskId: current && isSuccessful(current) ? current.taskId : undefined,
    outcome,
    timeout,
  })
  if (current && isRunning(current) && !page.signal.aborted && !liveTask.value) {
    subscribeTaskStream(page, current.taskId, current)
  }
  return false
}

async function stopGeneration() {
  const page = getCurrentPage()
  const task = liveTask.value
  if (!page || !isOwner.value || !task?.running || task.cancelling || task.phase === 'committing')
    return

  task.cancelling = true
  try {
    const { data } = await cancelChatTask(task.id, page.signal)
    if (!taskIsCurrent(page, task)) return
    const result = data.data
    if (result?.code === 'TASK_COMMITTING' || result?.status === 'committing') {
      setTaskPhase(task, 'committing')
    }
    if (
      data.code !== 0 ||
      result?.code === 'TASK_COMMITTING' ||
      result?.code === 'TASK_ALREADY_FINISHED'
    ) {
      throw new Error(result?.message || data.message || '无法停止生成，请重试')
    }
    cancelTimer = setTimeout(() => void confirmCancellation(page, task), CANCEL_CONFIRM_DELAY)
  } catch (error) {
    if (!taskIsCurrent(page, task)) return
    const data = isAxiosError<API.ChatTaskResponse<API.CancelChatTaskResult>>(error)
      ? error.response?.data
      : undefined
    if (data?.data?.code === 'TASK_COMMITTING' || data?.data?.status === 'committing') {
      setTaskPhase(task, 'committing')
    }
    clearCancellation(task)
    message.warning(
      data?.data?.message ||
        data?.message ||
        (error instanceof Error ? error.message : '停止请求失败，请重试'),
    )
  }
}

async function confirmCancellation(page: ChatPage, task: TaskSession) {
  if (!taskIsCurrent(page, task)) return
  try {
    const latest = await readActiveTask(page, CANCEL_READ_TIMEOUT, task)
    if (!taskIsCurrent(page, task)) return
    const stillRunning = await applyTaskSnapshot(page, task, latest, CANCEL_READ_TIMEOUT)
    if (!stillRunning || !taskIsCurrent(page, task)) return
    const loaded = await syncTaskUser(page, task, CANCEL_READ_TIMEOUT)
    if (!taskIsCurrent(page, task)) return
    if (!loaded) throw new Error('核对历史失败')
    if (task.phase === 'running') message.warning('生成仍在运行，可以重试停止')
  } catch {
    if (taskIsCurrent(page, task)) message.warning('取消状态待确认，请重试或刷新')
  } finally {
    if (taskIsCurrent(page, task)) clearCancellation(task)
  }
}

async function finishTask(
  page: ChatPage,
  task: TaskSession,
  result: {
    previewTaskId?: string
    error?: string
    terminal?: API.ChatTaskTerminalEvent
    outcome?: API.AgentProcessOutcome
    timeout?: number
  },
) {
  if (!taskIsCurrent(page, task)) return
  const { previewTaskId, error, terminal, timeout } = result
  const outcome = terminal?.status ?? result.outcome
  const cancelled = outcome === 'cancelled'
  closeTaskStream()
  clearCancellation(task)
  task.running = false
  task.assistant.content = getProcessMessageContent(
    terminal?.content ?? (cancelled ? undefined : task.assistant.content),
    outcome,
  )
  task.terminalError = error
  task.assistant.error = visibleTaskError(task.assistant.content, error)
  if (sourceStatus.value?.versioned === false) task.assistant.buildResult = terminal?.buildResult
  task.assistant.processRecord = terminal?.processRecord
  if (outcome) {
    // 旧流和仅有快照的恢复先显示本地过程，应用历史回读后换成已保存的记录。
    const finishedAt = Date.now()
    task.assistant.process = buildProcessFold(
      task.assistant.processRecord ?? {
        version: 1,
        startedAt: new Date(task.startedAt).toISOString(),
        finishedAt: new Date(finishedAt).toISOString(),
        durationMs: Math.max(0, finishedAt - task.startedAt),
        outcome,
        items: task.processItems,
      },
    )
    task.assistant.processOpen = task.assistant.manualProcessOpen ?? outcome === 'failed'
  } else if (task.assistant.process) {
    task.assistant.process = { ...task.assistant.process, isLive: false, pendingHistory: true }
  }
  tasksAwaitingHistory.value.push(task)
  liveTask.value = undefined
  checkingTask.value = true
  const refreshLegacyPreview = Boolean(previewTaskId) && !cancelled
  if (sourceStatus.value?.versioned !== false || refreshLegacyPreview) {
    void restorePreview(page, previewTaskId, refreshLegacyPreview)
  }

  const loaded = await loadChatHistory(page, { timeout })
  if (page.signal.aborted) return
  if (cancelled && timeout && !loaded) {
    message.warning('生成已停止，暂时无法同步对话历史')
  }
  checkingTask.value = false
  scrollToBottom(page)
}

function makePreviewUrl(taskId?: string) {
  const codeGenType = appInfo.value?.codeGenType || CodeGenTypeEnum.HTML
  const url = getStaticPreviewUrl(codeGenType, appId.value)
  return url && taskId ? `${url}?${new URLSearchParams({ task: taskId })}` : url
}

function previewAvailable(preview: Pick<ArtifactPreview, 'expiresAt'>) {
  return preview.expiresAt == null || Date.parse(preview.expiresAt) > Date.now()
}

function readArtifactPreview(item: Omit<ArtifactPreview, 'url'>, path: unknown) {
  if (
    typeof item.artifactId !== 'string' ||
    !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(item.artifactId) ||
    typeof item.commitId !== 'string' ||
    !/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(item.commitId) ||
    !previewAvailable(item)
  ) {
    return
  }
  const url = getVersionedPreviewUrl(path)
  if (url) return { artifactId: item.artifactId, commitId: item.commitId, url, expiresAt: item.expiresAt }
}

function acceptHistoryPreview(page: ChatPage, item: API.SourceHistoryPreview, show: boolean) {
  if (
    page.signal.aborted ||
    page.appId !== appId.value ||
    !isOwner.value ||
    sourceStatus.value?.versioned === false ||
    typeof item.buildId !== 'string' ||
    !item.buildId ||
    seenHistoryBuilds.has(item.buildId)
  ) {
    return
  }
  const target = readArtifactPreview(item, item.previewUrl)
  if (!target) return
  seenHistoryBuilds.add(item.buildId)
  historyPreviewRevision++
  latestHistoryPreview.value = { kind: 'history', target }
  if (show) openLatestHistoryPreview()
}

function openLatestHistoryPreview() {
  if (!versionedApp.value || !latestHistoryPreview.value) return
  if (!previewAvailable(latestHistoryPreview.value.target)) {
    latestHistoryPreview.value = undefined
    message.warning('历史预览已过期，可通过对话重新构建该版本。')
    return
  }
  alternatePreview.value = latestHistoryPreview.value
  previewOpen.value = true
}

function returnToCurrentPreview() {
  alternatePreview.value = undefined
  retrySourceStatus()
}

function retrySourceStatus() {
  const page = getCurrentPage()
  if (page && isOwner.value) void restorePreview(page)
}

async function restorePreview(page: ChatPage, taskId?: string, allowLegacy = true) {
  if (page.signal.aborted) return
  const requestId = ++previewRequest
  const publicationAtRead = publicationRevision
  const isCurrent = () => !page.signal.aborted && requestId === previewRequest
  if (isOwner.value && sourceStatus.value?.versioned !== false) {
    try {
      const res = await getAppSourceStatus(page.appId, page.signal)
      if (!isCurrent()) return
      const status = res.data.data
      if (
        res.data.code !== 0 ||
        status?.appId !== page.appId ||
        typeof status.versioned !== 'boolean' ||
        (versionedApp.value && !status.versioned)
      ) {
        throw new Error('应用版本状态无效')
      }
      sourceStatus.value = status
      sourceStatusError.value = false
      if (status.versioned) {
        if (publicationAtRead === publicationRevision) {
          const publication = status.delivery?.publication
          publishedVersion.value = publication?.status === 'PUBLISHED' ? publication : undefined
          deployUrl.value = getPublishedVersionUrl(
            publishedVersion.value ? publishedVersion.value.url : status.delivery?.legacyPublicationUrl,
          )
        }
        return
      }
    } catch {
      if (isCurrent()) sourceStatusError.value = true
      return
    }
  }
  if (!allowLegacy || versionedApp.value || (legacyPreviewUrl.value && !taskId)) return
  const url = makePreviewUrl(taskId)
  if (!url || url === legacyPreviewUrl.value) return
  try {
    const response = await fetch(url, {
      credentials: 'omit',
      cache: 'no-store',
      signal: page.signal,
    })
    void response.body?.cancel().catch(() => {})
    const isHtml = response.headers.get('content-type')?.startsWith('text/html')
    if (response.ok && isHtml && isCurrent()) {
      legacyPreviewUrl.value = url
      scrollToBottom(page)
    }
  } catch {
    // 探测失败时，已有预览保持可见。
  }
}

async function refreshPreview() {
  const page = getCurrentPage()
  if (page && !selectedArtifact.value && sourceStatus.value?.delivery?.legacyPreview) {
    const previousUrl = previewUrl.value
    await restorePreview(page)
    if (page.signal.aborted || previousUrl !== previewUrl.value) return
  }
  visualEditor.disconnect()
  previewKey.value++
}

function handleChatKey(event: KeyboardEvent) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  void sendMessage()
}

function useSuggestion(suggestion: string) {
  if (userInput.value.trim() || !isOwner.value || isChatBusy.value) return
  userInput.value = suggestion
  chatInput.value?.focus()
}

function toggleProjects() {
  stopResize()
  projectsOpen.value = !projectsOpen.value
}

function togglePreview() {
  stopResize()
  if (previewVisible.value) visualEditor.disconnect()
  previewOpen.value = !previewOpen.value
}

function applyPanelWidth(panel: ResizablePanel, width: number) {
  const min = panel === 'projects' ? MIN_PROJECTS_WIDTH : MIN_CHAT_WIDTH
  const max = panel === 'projects' ? maxProjectsWidth.value : maxChatWidth.value
  const setting = panel === 'projects' ? projectsWidth : chatWidth
  setting.value = Math.round(Math.max(min, Math.min(max, width)))
}

function startResize(event: PointerEvent, panel: ResizablePanel) {
  if (event.button !== 0 || activePointer || workspaceWidth.value <= NARROW_WIDTH) return
  const handle = event.currentTarget as HTMLElement
  handle.setPointerCapture(event.pointerId)
  activePointer = {
    id: event.pointerId,
    x: event.clientX,
    width: panel === 'projects' ? currentProjectsWidth.value : currentChatWidth.value,
  }
  activePanelResize.value = panel
  event.preventDefault()
}

function moveResize(event: PointerEvent) {
  const panel = activePanelResize.value
  if (!panel || activePointer?.id !== event.pointerId) return
  applyPanelWidth(panel, activePointer.width + event.clientX - activePointer.x)
}

function stopResize(event?: PointerEvent) {
  if (event && activePointer?.id !== event.pointerId) return
  activePointer = undefined
  activePanelResize.value = undefined
}

function resizeWithKeyboard(event: KeyboardEvent, panel: ResizablePanel) {
  if (workspaceWidth.value <= NARROW_WIDTH) return
  const width = panel === 'projects' ? currentProjectsWidth.value : currentChatWidth.value
  const target = {
    ArrowLeft: width - 16,
    ArrowRight: width + 16,
    Home: panel === 'projects' ? MIN_PROJECTS_WIDTH : MIN_CHAT_WIDTH,
    End: panel === 'projects' ? maxProjectsWidth.value : maxChatWidth.value,
  }[event.key]
  if (target == null) return
  event.preventDefault()
  applyPanelWidth(panel, target)
}

function scrollToBottom(page: ChatPage) {
  void nextTick(() => {
    if (!page.signal.aborted && messagesContainer.value) {
      messagesContainer.value.scrollTop = messagesContainer.value.scrollHeight
    }
  })
}

// 下载代码
const downloadCode = async () => {
  const page = getCurrentPage()
  if (!page || !isOwner.value || downloading.value) return
  downloading.value = true
  try {
    const API_BASE_URL = request.defaults.baseURL || ''
    const url = `${API_BASE_URL.replace(/\/$/, '')}/app/download/${page.appId}`
    const response = await fetch(url, {
      method: 'GET',
      credentials: 'include',
      signal: page.signal,
    })
    if (!response.ok) {
      throw new Error(`下载失败: ${response.status}`)
    }
    // 获取文件名
    const contentDisposition = response.headers.get('Content-Disposition')
    const fileName = contentDisposition?.match(/filename="(.+)"/)?.[1] || `app-${appId.value}.zip`
    // 下载文件
    const blob = await response.blob()
    if (page.signal.aborted) return
    const downloadUrl = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = downloadUrl
    link.download = fileName
    link.click()
    // 清理
    URL.revokeObjectURL(downloadUrl)
    message.success('代码下载成功')
  } catch (error) {
    if (!page.signal.aborted) {
      console.error('下载失败：', error)
      message.error('下载失败，请重试')
    }
  } finally {
    if (!page.signal.aborted) downloading.value = false
  }
}

// 部署应用
const deployApp = async () => {
  const page = getCurrentPage()
  if (!page || !canDeploy.value) return
  if (!getDeployBaseUrl()) {
    message.error('发布地址配置无效，请联系管理员')
    return
  }

  dismissDeployNotice()
  if (versionedApp.value) {
    const target = selectedArtifact.value
    if (!target) return
    if (!previewAvailable(target)) {
      message.warning('该预览已过期，请重新获取预览后部署。')
      return
    }
    await openDeployConfirmation(page, target, alternatePreview.value)
    return
  }
  deploying.value = true
  try {
    const res = await deployAppApi(
      { appId: page.appId as unknown as number },
      { signal: page.signal },
    )
    if (page.signal.aborted) return
    if (res.data.code !== 0 || !res.data.data) throw new Error(res.data.message || '请重试')
    // 服务端提供发布标识，用户打开的链接统一使用前端配置的发布域名。
    const key = new URL(res.data.data).pathname.split('/').filter(Boolean).pop()
    if (!key || !/^[A-Za-z0-9_-]+$/.test(key)) throw new Error('服务器未返回有效的发布地址')
    deployUrl.value = getDeployUrl(key)
    notifyDeploymentSucceeded()
  } catch (error) {
    if (!page.signal.aborted) {
      message.error('部署失败：' + (error instanceof Error ? error.message : '请重试'))
    }
  } finally {
    if (!page.signal.aborted) deploying.value = false
  }
}

function getPublishedVersionUrl(url?: string | null) {
  if (!url) return ''
  try {
    const published = new URL(url)
    const key = /^\/([A-Za-z0-9_-]+)\/$/.exec(published.pathname)?.[1]
    if (!key || !['http:', 'https:'].includes(published.protocol) || /[@?#]/.test(url)) return ''
    return getDeployUrl(key)
  } catch {
    return ''
  }
}

function reopenConfirmationPreview() {
  const dialog = deployConfirmation.value
  if (dialog?.phase !== 'expired') return
  if (!previewAvailable(dialog.target)) {
    message.warning('原预览已过期，可通过对话重新构建该版本。')
    return
  }
  alternatePreview.value =
    currentArtifact.value?.artifactId === dialog.target.artifactId
      ? undefined
      : (dialog.alternate ?? { target: dialog.target, kind: 'previous' })
  previewOpen.value = true
  resetDeployConfirmation()
}

function notifyDeploymentSucceeded() {
  showDeployNotice.value = true
  deployNoticeTimer = setTimeout(dismissDeployNotice, 5000)
}

function dismissDeployNotice() {
  clearTimeout(deployNoticeTimer)
  showDeployNotice.value = false
}

async function copyDeployUrl() {
  const page = getCurrentPage()
  try {
    await navigator.clipboard.writeText(deployUrl.value)
    if (!page?.signal.aborted) message.success('发布链接已复制')
  } catch {
    if (!page?.signal.aborted) message.error('复制失败，请打开网站后复制地址')
  }
}

// 在新窗口打开预览
const openInNewTab = () => {
  if (previewUrl.value) {
    window.open(previewUrl.value, '_blank', 'noopener,noreferrer')
  }
}

const onIframeLoad = (event: Event) => {
  const iframe = previewFrame.value
  if (
    canEditPreview.value &&
    iframe &&
    event.currentTarget === iframe &&
    iframe.src === previewUrl.value
  ) {
    visualEditor.onIframeLoad(iframe)
  }
}

// 编辑应用
const editApp = () => {
  if (isOwner.value && appInfo.value?.id) {
    router.push(`/app/edit/${appInfo.value.id}`)
  }
}

// 删除应用
const deleteApp = async () => {
  const page = getCurrentPage()
  const id = appInfo.value?.id
  if (!page || !id || !isOwner.value) return

  try {
    const res = await deleteAppApi({ id }, { signal: page.signal })
    if (page.signal.aborted) return
    if (res.data.code === 0) {
      message.success('删除成功')
      drafts.delete(page.appId)
      projectRecords.value = projectRecords.value.filter(
        (project) => String(project.id) !== page.appId,
      )
      appInfo.value = undefined
      appDetailVisible.value = false
      void router.push({ name: '应用对话', params: { id: '' } })
    } else {
      message.error('删除失败：' + res.data.message)
    }
  } catch (error) {
    if (!page.signal.aborted) {
      console.error('删除失败：', error)
      message.error('删除失败')
    }
  }
}

const toggleEditMode = () => {
  if (!canEditPreview.value) return
  if (!visualEditor.toggleEditMode()) {
    message.warning('预览尚未连接，暂时无法编辑')
  }
}

const clearSelectedElement = () => {
  selectedElementInfo.value = null
  visualEditor.clearSelection()
}

const getInputPlaceholder = () => {
  if (selectedElementInfo.value) {
    return `正在编辑 ${selectedElementInfo.value.tagName.toLowerCase()} 元素，描述您想要的修改...`
  }
  return '告诉派蒙你想改些什么…'
}

function onPreviewMessage(event: MessageEvent) {
  if (canEditPreview.value) visualEditor.handleIframeMessage(event)
}

watch(
  accountId,
  (account) => {
    projectsController?.abort()
    projectsController = undefined
    projectRecords.value = []
    projectsPage = 1
    projectsLoading.value = false
    projectsError.value = false
    moreProjects.value = false
    if (account) {
      projectsController = new AbortController()
      void loadMoreProjects()
    }
  },
  { immediate: true },
)

async function loadWorkspace(page: ChatPage, initial?: Draft) {
  checkingTask.value = true
  workspaceError.value = ''
  workspaceRetryable.value = false
  try {
    await fetchAppInfo(page, initial)
  } finally {
    if (!page.signal.aborted) checkingTask.value = false
  }
}

function retryWorkspace() {
  const page = getCurrentPage()
  if (page && !checkingTask.value) void loadWorkspace(page)
}

watch(
  [() => route.params.id, accountId, isAdmin],
  ([nextId, account], previous) => {
    if (draftAccount !== account) {
      drafts.clear()
      draftAccount = account
    } else if (appId.value && appInfo.value) {
      drafts.set(appId.value, {
        text: userInput.value,
        images: snapshotReady(),
        revision: draftRevision,
        pending: pendingDraft,
        confirmationRequired: confirmationRequired.value,
        previewOpen: previewOpen.value,
      })
    }
    pageController?.abort()
    closeTaskStream()
    clearCancellation()
    stopResize()
    clearImages()
    pageController = new AbortController()
    appId.value = typeof nextId === 'string' ? nextId : ''
    const saved = drafts.get(appId.value)
    appInfo.value = undefined
    historyMessages.value = []
    liveTask.value = undefined
    tasksAwaitingHistory.value = []
    userInput.value = saved?.text ?? ''
    if (saved) restoreReady(saved.images)
    pendingDraft = saved?.pending
    confirmationRequired.value = saved?.confirmationRequired ?? false
    canStartInitial.value = false
    historyCursor = undefined
    hasMoreHistory.value = false
    loadingHistory.value = false
    historyError.value = false
    checkingTask.value = false
    submitting.value = false
    workspaceError.value = ''
    workspaceRetryable.value = false
    visualEditor.disconnect()
    draftRevision = saved?.revision ?? 0
    legacyPreviewUrl.value = ''
    sourceStatus.value = undefined
    sourceStatusError.value = false
    seenHistoryBuilds.clear()
    latestHistoryPreview.value = undefined
    alternatePreview.value = undefined
    previewOpen.value = saved?.previewOpen ?? true
    deployUrl.value = ''
    publishedVersion.value = undefined
    deploying.value = false
    resetDeployConfirmation()
    downloading.value = false
    appDetailVisible.value = false
    dismissDeployNotice()
    if (!appId.value) projectsOpen.value = true
    else if (nextId !== previous?.[0] && window.innerWidth <= NARROW_WIDTH)
      projectsOpen.value = false

    const page = getCurrentPage()
    if (page && account) void loadWorkspace(page, consumeInitialChat(page))
  },
  { immediate: true },
)

onMounted(() => {
  window.addEventListener('message', onPreviewMessage)
  const grid = workspaceGrid.value
  if (grid) {
    workspaceWidth.value = grid.clientWidth
    workspaceObserver = new ResizeObserver(() => {
      workspaceWidth.value = grid.clientWidth
      if (workspaceWidth.value <= NARROW_WIDTH) stopResize()
    })
    workspaceObserver.observe(grid)
  }
})

onUnmounted(() => {
  projectsController?.abort()
  pageController?.abort()
  closeTaskStream()
  clearCancellation()
  visualEditor.disconnect()
  resetDeployConfirmation()
  workspaceObserver?.disconnect()
  dismissDeployNotice()
  window.removeEventListener('message', onPreviewMessage)
})
</script>

<style scoped src="@/pages/app/workspace.css"></style>
