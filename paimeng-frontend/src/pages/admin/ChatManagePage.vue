<template>
  <section class="creation-shell admin-page">
    <div class="admin-content">
      <h1>对话管理</h1>
      <a-form class="admin-filters" layout="inline" :model="filters" @finish="search">
        <a-form-item label="消息内容" name="message">
          <a-input v-model:value="filters.message" placeholder="输入消息内容" allow-clear />
        </a-form-item>
        <a-form-item label="消息类型" name="messageType">
          <a-select v-model:value="filters.messageType" style="min-width: 112px">
            <a-select-option value="">全部</a-select-option>
            <a-select-option value="user">用户消息</a-select-option>
            <a-select-option value="assistant">AI 消息</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="应用 ID" name="appId" :rules="idRules">
          <a-input v-model:value="filters.appId" placeholder="输入应用 ID" inputmode="numeric" />
        </a-form-item>
        <a-form-item label="用户 ID" name="userId" :rules="idRules">
          <a-input v-model:value="filters.userId" placeholder="输入用户 ID" inputmode="numeric" />
        </a-form-item>
        <a-form-item class="admin-filter-actions">
          <a-space>
            <a-button type="primary" class="admin-primary" html-type="submit">搜索</a-button>
            <a-button class="admin-secondary" @click="reset">重置</a-button>
          </a-space>
        </a-form-item>
      </a-form>

      <a-table
        class="admin-table"
        row-key="id"
        :columns="columns"
        :data-source="rows"
        :loading="loading"
        :pagination="pagination"
        :scroll="{ x: 1080 }"
        @change="changePage"
      >
        <template #emptyText>
          <div class="admin-table-state" role="status">
            <template v-if="loadFailed">
              加载对话列表失败
              <a-button class="admin-secondary" size="small" @click="fetchRows">重试</a-button>
            </template>
            <template v-else>{{ loading ? '正在加载…' : '没有符合条件的对话消息' }}</template>
          </div>
        </template>
        <template #bodyCell="{ column, record }">
          <template v-if="column.dataIndex === 'message'">
            <a-tooltip :title="record.message">
              <span class="admin-ellipsis">{{ record.message || '—' }}</span>
            </a-tooltip>
          </template>
          <template v-else-if="column.dataIndex === 'messageType'">
            <a-tag
              class="admin-tag"
              :class="{ 'admin-tag-highlight': record.messageType === 'assistant' }"
            >
              {{ record.messageType === 'user' ? '用户消息' : 'AI 消息' }}
            </a-tag>
          </template>
          <template v-else-if="column.dataIndex === 'createTime'">
            {{ formatTime(record.createTime) }}
          </template>
          <template v-else-if="column.key === 'action'">
            <RouterLink
              v-if="record.appId"
              class="ant-btn ant-btn-link admin-row-action"
              :to="{
                name: '后台对话详情',
                params: { id: record.appId },
                query: listQuery(applied),
              }"
            >
              查看对话
            </RouterLink>
          </template>
        </template>
      </a-table>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { type TableProps } from 'ant-design-vue'
import { listAllChatHistoryByPageForAdmin } from '@/api/chatHistoryController'
import { formatTime } from '@/utils/time'
import '@/assets/creation.css'
import './admin.css'

const route = useRoute()
const router = useRouter()
const columns = [
  { title: 'ID', dataIndex: 'id', width: 175 },
  { title: '消息内容', dataIndex: 'message', ellipsis: true },
  { title: '消息类型', dataIndex: 'messageType', width: 100 },
  { title: '应用 ID', dataIndex: 'appId', width: 175 },
  { title: '用户 ID', dataIndex: 'userId', width: 175 },
  { title: '创建时间', dataIndex: 'createTime', width: 166 },
  { title: '操作', key: 'action', width: 102 },
]

const pageSizes = [10, 20, 50, 100]
const emptyFilters = { message: '', messageType: '', appId: '', userId: '' }
const filters = reactive({ ...emptyFilters })
const rows = ref<API.ChatHistory[]>([])
const total = ref(0)
const loading = ref(false)
const loadFailed = ref(false)
let pending: AbortController | undefined

function validId(value: string) {
  return /^[1-9]\d{0,18}$/.test(value) && (value.length < 19 || value <= '9223372036854775807')
}

const idRules = [
  {
    trigger: 'blur',
    validator: (_rule: unknown, value: string) =>
      !value?.trim() || validId(value.trim())
        ? Promise.resolve()
        : Promise.reject(new Error('请输入有效的数字 ID')),
  },
]

function queryValue(key: string) {
  const value = route.query[key]
  return typeof value === 'string' ? value.trim() : ''
}

function queryId(key: string) {
  const value = queryValue(key)
  return validId(value) ? value : ''
}

const applied = computed(() => {
  const rawPage = queryValue('pageNum')
  const rawSize = queryValue('pageSize')
  const page = /^\d+$/.test(rawPage) ? Number(rawPage) : 1
  const size = /^\d+$/.test(rawSize) ? Number(rawSize) : 10
  const messageType = queryValue('messageType')
  return {
    message: queryValue('message'),
    messageType: messageType === 'user' || messageType === 'assistant' ? messageType : '',
    appId: queryId('appId'),
    userId: queryId('userId'),
    pageNum: Number.isInteger(page) && page > 0 && page <= 2147483647 ? page : 1,
    pageSize: pageSizes.includes(size) ? size : 10,
  }
})

function listQuery(state: typeof applied.value): LocationQueryRaw {
  return {
    message: state.message || undefined,
    messageType: state.messageType || undefined,
    appId: state.appId || undefined,
    userId: state.userId || undefined,
    pageNum: state.pageNum === 1 ? undefined : state.pageNum,
    pageSize: state.pageSize === 10 ? undefined : state.pageSize,
  }
}

const pagination = computed(() =>
  loadFailed.value
    ? false
    : {
        current: applied.value.pageNum,
        pageSize: applied.value.pageSize,
        total: total.value,
        showSizeChanger: true,
        pageSizeOptions: pageSizes.map(String),
        showTotal: (count: number) => `共 ${count} 条`,
      },
)

async function fetchRows() {
  pending?.abort()
  const request = new AbortController()
  pending = request
  loading.value = true
  loadFailed.value = false
  const { appId, userId, message, messageType, pageNum, pageSize } = applied.value
  try {
    // 后端用长整数 ID，按字符串传输可保留全部位数。
    const res = await listAllChatHistoryByPageForAdmin(
      {
        appId: appId ? (appId as unknown as number) : undefined,
        userId: userId ? (userId as unknown as number) : undefined,
        message: message || undefined,
        messageType: messageType || undefined,
        pageNum,
        pageSize,
      },
      { signal: request.signal },
    )
    if (request.signal.aborted) return
    const page = res.data.data
    if (res.data.code !== 0 || !page) throw new Error('加载对话列表失败')
    rows.value = page.records ?? []
    total.value = Number(page.totalRow ?? 0)
  } catch {
    if (request.signal.aborted) return
    rows.value = []
    total.value = 0
    loadFailed.value = true
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

watch(
  applied,
  ({ message, messageType, appId, userId }) => {
    if (route.name !== '对话管理') return
    Object.assign(filters, { message, messageType, appId, userId })
    void fetchRows()
  },
  { immediate: true },
)
onBeforeUnmount(() => pending?.abort())

function navigateList(state: typeof applied.value) {
  const target = { name: '对话管理', query: listQuery(state) }
  if (router.resolve(target).fullPath === route.fullPath) {
    void fetchRows()
    return
  }
  void router.push(target)
}

function search() {
  navigateList({
    ...applied.value,
    ...filters,
    message: filters.message.trim(),
    appId: filters.appId.trim(),
    userId: filters.userId.trim(),
    pageNum: 1,
  })
}

function reset() {
  Object.assign(filters, emptyFilters)
  navigateList({ ...applied.value, ...emptyFilters, pageNum: 1 })
}

const changePage: TableProps['onChange'] = ({ current = 1, pageSize = 10 }) => {
  navigateList({
    ...applied.value,
    pageNum: pageSize === applied.value.pageSize ? current : 1,
    pageSize,
  })
}
</script>
