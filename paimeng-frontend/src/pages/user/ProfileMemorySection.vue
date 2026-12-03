<template>
  <section class="paimeng-panel memory-panel" aria-labelledby="profile-memory-title">
    <div class="memory-heading">
      <h2 id="profile-memory-title" class="paimeng-panel-title">偏好与画像</h2>
      <span class="memory-label">长期记忆</span>
    </div>
    <p class="memory-intro">派蒙会在后续对话中参考这些内容，你可以随时修改。</p>
    <div v-if="loading" class="memory-loading" role="status" aria-label="正在加载长期记忆">
      <a-skeleton active :title="false" :paragraph="{ rows: 2 }" />
      <a-skeleton active :title="false" :paragraph="{ rows: 2 }" />
    </div>
    <div v-else-if="loadError" class="memory-actions">
      <p class="paimeng-form-error" role="alert">{{ loadError }}</p>
      <a-button class="paimeng-button-secondary" @click="load">重新加载</a-button>
    </div>
    <article
      v-for="item in loading || loadError ? [] : regions"
      :key="item.region"
      class="memory-block"
    >
      <h3 :id="`memory-heading-${item.region}`">{{ item.label }}</h3>
      <form v-if="state[item.region].draft !== null" @submit.prevent="saveDraft(item.region)">
        <textarea
          :id="`memory-editor-${item.region}`"
          v-model="state[item.region].draft"
          class="ant-input memory-editor"
          rows="5"
          :disabled="state[item.region].saving"
          :aria-labelledby="`memory-heading-${item.region}`"
          :aria-describedby="`memory-count-${item.region}`"
          :aria-invalid="byteLength(state[item.region].draft ?? '') > maxBytes"
          @input="state[item.region].error = ''"
        />
        <p
          :id="`memory-count-${item.region}`"
          class="memory-count"
          :class="{ 'memory-danger': byteLength(state[item.region].draft ?? '') > maxBytes }"
        >
          {{ counter(state[item.region].draft ?? '') }}
        </p>
        <div class="memory-actions">
          <a-button
            class="paimeng-button-secondary"
            :disabled="state[item.region].saving"
            @click="cancelEdit(item.region)"
          >
            取消
          </a-button>
          <a-button
            class="paimeng-button-primary"
            type="primary"
            html-type="submit"
            :loading="state[item.region].saving"
            :disabled="byteLength(state[item.region].draft ?? '') > maxBytes"
          >
            保存
          </a-button>
        </div>
      </form>
      <template v-else>
        <p v-if="state[item.region].document.text" class="memory-text">
          {{ state[item.region].document.text }}
        </p>
        <p v-else class="memory-empty">{{ item.empty }}</p>
        <div class="memory-actions">
          <a-button
            :id="`memory-edit-${item.region}`"
            class="paimeng-button-secondary"
            :aria-label="`编辑${item.label}`"
            :disabled="state[item.region].saving"
            @click="startEdit(item.region)"
          >
            编辑
          </a-button>
          <a-button
            v-if="state[item.region].document.text"
            :id="`memory-clear-${item.region}`"
            type="text"
            danger
            :aria-label="`清空${item.label}`"
            :disabled="state[item.region].saving"
            @click="askClear(item.region)"
          >
            清空
          </a-button>
        </div>
      </template>
      <p v-if="state[item.region].error" class="paimeng-form-error" role="alert">
        {{ state[item.region].error }}
      </p>
    </article>
    <a-modal
      :open="clearOpen"
      :title="`清空${clearLabel}？`"
      ok-text="清空"
      cancel-text="取消"
      ok-type="danger"
      :focus-trigger-after-close="false"
      :after-close="restoreClearFocus"
      :confirm-loading="clearing"
      :cancel-button-props="{ disabled: clearing }"
      :closable="!clearing"
      :keyboard="!clearing"
      :mask-closable="!clearing"
      @ok="confirmClear"
      @cancel="clearOpen = false"
    >
      <p>这段记忆会被清空，之后可以重新编辑。</p>
    </a-modal>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { message } from 'ant-design-vue'
import {
  getProfileMemory,
  profileRequestError,
  saveProfileMemory,
  type ProfileMemoryDocument,
  type ProfileMemoryRegion,
} from '@/api/userProfile'

const regions = [
  { region: 'userPreference', label: '个人偏好', empty: '派蒙还没有记录你的个人偏好。' },
  { region: 'userPortrait', label: '用户画像', empty: '派蒙还没有记录你的用户画像。' },
] as const
const maxBytes = 4096
const encoder = new TextEncoder()
const blankText = /^\p{White_Space}*$/u

interface MemoryState {
  document: ProfileMemoryDocument
  draft: string | null
  baseVersion: string
  saving: boolean
  error: string
}

function emptyState(): MemoryState {
  return {
    document: { text: '', version: '0' },
    draft: null,
    baseVersion: '0',
    saving: false,
    error: '',
  }
}

const state = reactive({ userPreference: emptyState(), userPortrait: emptyState() })
const loading = ref(true)
const loadError = ref('')
const clearOpen = ref(false)
const clearTarget = ref<{ region: ProfileMemoryRegion; version: string }>()
const clearing = computed(() => !!clearTarget.value && state[clearTarget.value.region].saving)
const clearLabel = computed(
  () => regions.find(({ region }) => region === clearTarget.value?.region)?.label ?? '',
)

function byteLength(text: string) {
  return encoder.encode(text).length
}

function counter(text: string) {
  const bytes = byteLength(text)
  if (bytes > maxBytes) return `${bytes} / ${maxBytes} 字节，已超出上限`
  if (blankText.test(text)) return '内容为空，保存后会清空这段记忆'
  return `${bytes} / ${maxBytes} 字节`
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await getProfileMemory()
    if (data.code !== 0 || !data.data) {
      loadError.value = data.message || '读取长期记忆失败，请重试'
      return
    }
    state.userPreference.document = data.data.userPreference
    state.userPortrait.document = data.data.userPortrait
  } catch (error) {
    loadError.value = profileRequestError(error, '读取长期记忆失败，请检查网络后重试')
  } finally {
    loading.value = false
  }
}

onMounted(load)

async function startEdit(region: ProfileMemoryRegion) {
  const item = state[region]
  item.draft = item.document.text
  item.baseVersion = item.document.version
  item.error = ''
  await nextTick()
  document.getElementById(`memory-editor-${region}`)?.focus()
}

async function cancelEdit(region: ProfileMemoryRegion) {
  state[region].draft = null
  state[region].error = ''
  await nextTick()
  document.getElementById(`memory-edit-${region}`)?.focus()
}

function saveDraft(region: ProfileMemoryRegion) {
  const { draft, baseVersion } = state[region]
  if (draft !== null && byteLength(draft) <= maxBytes) return save(region, draft, baseVersion)
}

function askClear(region: ProfileMemoryRegion) {
  clearTarget.value = { region, version: state[region].document.version }
  clearOpen.value = true
}

async function confirmClear() {
  const target = clearTarget.value
  if (!target || clearing.value) return
  await save(target.region, '', target.version)
  clearOpen.value = false
}

function restoreClearFocus() {
  const region = clearTarget.value?.region
  if (region) {
    const clearButton = document.getElementById(
      `memory-clear-${region}`,
    ) as HTMLButtonElement | null
    const editButton = document.getElementById(`memory-edit-${region}`)
    const trigger = clearButton && !clearButton.disabled ? clearButton : editButton
    trigger?.focus()
  }
}

async function save(region: ProfileMemoryRegion, text: string, baseVersion: string) {
  const item = state[region]
  if (item.saving) return
  let refocus = false
  item.saving = true
  item.error = ''
  try {
    const { data } = await saveProfileMemory(region, text, baseVersion)
    if (data.code !== 0 || !data.data) {
      item.error = data.message || '保存记忆失败，请重试'
      return
    }
    const wasEditing = item.draft !== null
    const { text: savedText, version, overwritten } = data.data
    refocus = wasEditing
    item.document = { text: savedText, version }
    item.draft = null
    if (overwritten) {
      message.warning(
        savedText ? '已保存，并覆盖了此期间更新的内容' : '已清空，并覆盖了此期间更新的内容',
      )
    } else {
      message.success(savedText ? '记忆已保存' : '记忆已清空')
    }
  } catch (error) {
    item.error = profileRequestError(error, '保存记忆失败，请检查网络后重试')
  } finally {
    item.saving = false
  }
  if (refocus) {
    await nextTick()
    document.getElementById(`memory-edit-${region}`)?.focus()
  }
}
</script>

<style scoped>
.memory-panel {
  padding: clamp(16px, 4vw, 26px);
  border-inline-start: 3px solid var(--ink);
  background: #fcfaf4;
}

.memory-heading,
.memory-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
}

.memory-heading .paimeng-panel-title {
  margin: 0;
}

.memory-label {
  padding: 2px 8px;
  border: 1px solid var(--line);
  border-radius: 999px;
  color: var(--muted);
  font-size: 12px;
}

.memory-intro,
.memory-empty,
.memory-count {
  color: var(--muted);
}

.memory-intro {
  margin: 8px 0 0;
}

.memory-loading,
.memory-block,
.memory-panel > .memory-actions {
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
}

.memory-block h3 {
  margin: 0 0 8px;
  font-size: 15px;
}

.memory-text {
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.memory-editor {
  width: 100%;
  resize: vertical;
}

.memory-count {
  margin: 6px 0 12px;
  font-size: 13px;
}

.memory-danger {
  color: var(--danger);
}

.memory-block > .paimeng-form-error {
  margin: 8px 0 0;
}

@media (max-width: 700px) {
  .memory-actions :deep(.ant-btn) {
    min-height: 44px;
  }
}
</style>
