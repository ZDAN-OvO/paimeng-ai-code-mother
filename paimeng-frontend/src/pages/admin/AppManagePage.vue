<template>
  <section class="creation-shell admin-page">
    <div class="admin-content">
      <h1>应用管理</h1>
      <a-form class="admin-filters" layout="inline" :model="filters" @finish="search">
        <a-form-item label="应用名称">
          <a-input v-model:value="filters.appName" placeholder="输入应用名称" allow-clear />
        </a-form-item>
        <a-form-item label="创建者" name="userId" :rules="idRules">
          <a-input v-model:value="filters.userId" placeholder="输入用户 ID" inputmode="numeric" />
        </a-form-item>
        <a-form-item label="生成类型">
          <a-select v-model:value="filters.codeGenType" style="min-width: 135px">
            <a-select-option value="">全部</a-select-option>
            <a-select-option
              v-for="option in CODE_GEN_TYPE_OPTIONS"
              :key="option.value"
              :value="option.value"
            >
              {{ option.label }}
            </a-select-option>
          </a-select>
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
        :scroll="{ x: 1340 }"
        @change="changePage"
      >
        <template #emptyText>
          <div class="admin-table-state" role="status">
            <template v-if="loadFailed">
              加载应用列表失败
              <a-button class="admin-secondary" size="small" @click="fetchRows">重试</a-button>
            </template>
            <template v-else>{{ loading ? '正在加载…' : '没有符合条件的应用' }}</template>
          </div>
        </template>
        <template #bodyCell="{ column, record }">
          <template v-if="column.dataIndex === 'cover'">
            <a-image
              v-if="record.cover"
              :src="record.cover"
              :width="72"
              :height="48"
              class="app-cover"
            />
            <span v-else class="admin-muted">无封面</span>
          </template>
          <template v-else-if="column.dataIndex === 'initPrompt'">
            <a-tooltip :title="record.initPrompt">
              <span class="admin-ellipsis">{{ record.initPrompt || '—' }}</span>
            </a-tooltip>
          </template>
          <template v-else-if="column.dataIndex === 'codeGenType'">
            {{ formatCodeGenType(record.codeGenType) }}
          </template>
          <template v-else-if="column.dataIndex === 'priority'">
            <a-tag v-if="record.priority === 99" class="admin-tag admin-tag-highlight">精选</a-tag>
            <span v-else>{{ record.priority ?? 0 }}</span>
          </template>
          <template v-else-if="column.dataIndex === 'deployedTime'">
            <span v-if="record.deployedTime">{{ formatTime(record.deployedTime) }}</span>
            <span v-else class="admin-muted">未部署</span>
          </template>
          <template v-else-if="column.dataIndex === 'createTime'">
            {{ formatTime(record.createTime) }}
          </template>
          <template v-else-if="column.dataIndex === 'user'">
            <UserInfo :user="record.user" size="small" />
          </template>
          <template v-else-if="column.key === 'action' && record.id">
            <a-space :size="3">
              <RouterLink
                class="ant-btn ant-btn-link ant-btn-sm admin-row-action"
                :to="{ name: '后台编辑应用', params: { id: record.id } }"
              >
                编辑
              </RouterLink>
              <a-button
                type="link"
                size="small"
                class="admin-row-action"
                :disabled="updating.has(record.id)"
                @click="toggleFeatured(record)"
              >
                {{ record.priority === 99 ? '取消精选' : '精选' }}
              </a-button>
              <a-popconfirm
                :title="`确定删除应用「${record.appName || record.id}」？`"
                ok-text="删除"
                cancel-text="取消"
                :ok-button-props="{ danger: true }"
                @confirm="deleteRecord(record)"
              >
                <a-button
                  type="link"
                  size="small"
                  danger
                  class="admin-row-action"
                  :disabled="updating.has(record.id)"
                >
                  删除
                </a-button>
              </a-popconfirm>
            </a-space>
          </template>
        </template>
      </a-table>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { message, type TableProps } from 'ant-design-vue'
import { deleteAppByAdmin, listAppVoByPageByAdmin, updateAppByAdmin } from '@/api/appController'
import UserInfo from '@/components/UserInfo.vue'
import { CODE_GEN_TYPE_OPTIONS, formatCodeGenType } from '@/utils/codeGenTypes'
import { formatTime } from '@/utils/time'
import '@/assets/creation.css'
import './admin.css'

const columns = [
  { title: 'ID', dataIndex: 'id', width: 175 },
  { title: '应用名称', dataIndex: 'appName', width: 140, ellipsis: true },
  { title: '封面', dataIndex: 'cover', width: 96 },
  { title: '初始提示词', dataIndex: 'initPrompt', ellipsis: true },
  { title: '生成类型', dataIndex: 'codeGenType', width: 105 },
  { title: '优先级', dataIndex: 'priority', width: 82 },
  { title: '部署时间', dataIndex: 'deployedTime', width: 166 },
  { title: '创建者', dataIndex: 'user', width: 112 },
  { title: '创建时间', dataIndex: 'createTime', width: 166 },
  { title: '操作', key: 'action', width: 158 },
]

const emptyFilters = { appName: '', userId: '', codeGenType: '' }
const filters = reactive({ ...emptyFilters })
const query = reactive({ ...emptyFilters, pageNum: 1, pageSize: 10 })
const rows = ref<API.AppVO[]>([])
const total = ref(0)
const loading = ref(false)
const loadFailed = ref(false)
const updating = reactive(new Set<number>())
let pending: AbortController | undefined
let unmounted = false

const idRules = [
  {
    trigger: 'blur',
    validator: (_rule: unknown, value: string) => {
      const id = value?.trim() ?? ''
      const valid = /^[1-9]\d{0,18}$/.test(id) && (id.length < 19 || id <= '9223372036854775807')
      return !id || valid ? Promise.resolve() : Promise.reject(new Error('请输入有效的数字 ID'))
    },
  },
]

const pagination = computed(() =>
  loadFailed.value
    ? false
    : {
        current: query.pageNum,
        pageSize: query.pageSize,
        total: total.value,
        showSizeChanger: true,
        showTotal: (count: number) => `共 ${count} 条`,
      },
)

async function fetchRows() {
  pending?.abort()
  const request = new AbortController()
  pending = request
  loading.value = true
  loadFailed.value = false
  try {
    const res = await listAppVoByPageByAdmin(
      {
        ...query,
        appName: query.appName || undefined,
        codeGenType: query.codeGenType || undefined,
        userId: query.userId ? (query.userId as unknown as number) : undefined,
      },
      { signal: request.signal },
    )
    if (request.signal.aborted) return
    const page = res.data.data
    if (res.data.code !== 0 || !page) throw new Error('加载应用列表失败')
    total.value = Number(page.totalRow ?? 0)
    const lastPage = Math.max(1, Math.ceil(total.value / query.pageSize))
    if (query.pageNum > lastPage) {
      query.pageNum = lastPage
      void fetchRows()
      return
    }
    rows.value = page.records ?? []
  } catch {
    if (request.signal.aborted) return
    rows.value = []
    total.value = 0
    loadFailed.value = true
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

function search() {
  Object.assign(query, {
    appName: filters.appName.trim(),
    userId: filters.userId.trim(),
    codeGenType: filters.codeGenType,
    pageNum: 1,
  })
  void fetchRows()
}

function reset() {
  Object.assign(filters, emptyFilters)
  search()
}

const changePage: TableProps['onChange'] = ({ current = 1, pageSize = 10 }) => {
  query.pageNum = pageSize === query.pageSize ? current : 1
  query.pageSize = pageSize
  void fetchRows()
}

async function toggleFeatured(app: API.AppVO) {
  const id = app.id
  if (!id || updating.has(id)) return
  const priority = app.priority === 99 ? 0 : 99
  updating.add(id)
  try {
    const res = await updateAppByAdmin({ id, priority })
    if (res.data.code !== 0 || res.data.data === false) {
      message.error(res.data.message || '更新精选状态失败')
      return
    }
    message.success(priority === 99 ? '已设为精选' : '已取消精选')
    if (!unmounted) void fetchRows()
  } catch {
    message.error('更新精选状态失败')
  } finally {
    updating.delete(id)
  }
}

async function deleteRecord(app: API.AppVO) {
  const id = app.id
  if (!id || updating.has(id)) return
  updating.add(id)
  try {
    const res = await deleteAppByAdmin({ id })
    if (res.data.code !== 0 || res.data.data === false) {
      message.error(res.data.message || '删除应用失败')
      return
    }
    message.success('应用已删除')
    if (!unmounted) void fetchRows()
  } catch {
    message.error('删除应用失败')
  } finally {
    updating.delete(id)
  }
}

onMounted(fetchRows)
onBeforeUnmount(() => {
  unmounted = true
  pending?.abort()
})
</script>

<style scoped>
.app-cover {
  border-radius: 6px;
  object-fit: cover;
}
</style>
