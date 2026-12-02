<template>
  <section class="creation-shell admin-page">
    <div class="admin-content">
      <h1>用户管理</h1>
      <a-form class="admin-filters" layout="inline" :model="filters" @finish="search">
        <a-form-item label="账号">
          <a-input v-model:value="filters.userAccount" placeholder="输入账号" allow-clear />
        </a-form-item>
        <a-form-item label="用户名">
          <a-input v-model:value="filters.userName" placeholder="输入用户名" allow-clear />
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
        :scroll="{ x: 960 }"
        @change="changePage"
      >
        <template #emptyText>
          <div class="admin-table-state" role="status">
            <template v-if="loadFailed">
              加载用户列表失败
              <a-button class="admin-secondary" size="small" @click="fetchRows">重试</a-button>
            </template>
            <template v-else>{{ loading ? '正在加载…' : '没有符合条件的用户' }}</template>
          </div>
        </template>
        <template #bodyCell="{ column, record }">
          <template v-if="column.dataIndex === 'userAvatar'">
            <UserAvatar :src="record.userAvatar" :name="record.userName || record.userAccount || '用'" />
          </template>
          <template v-else-if="column.dataIndex === 'userRole'">
            <a-tag
              class="admin-tag"
              :class="{ 'admin-tag-highlight': record.userRole === 'admin' }"
            >
              {{ record.userRole === 'admin' ? '管理员' : '普通用户' }}
            </a-tag>
          </template>
          <template v-else-if="column.dataIndex === 'createTime'">
            {{ formatTime(record.createTime) }}
          </template>
          <template v-else-if="column.key === 'action' && record.id">
            <a-popconfirm
              :title="`确定删除用户「${record.userName || record.userAccount || record.id}」？`"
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
                :disabled="deleting.has(record.id)"
              >
                删除
              </a-button>
            </a-popconfirm>
          </template>
        </template>
      </a-table>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { message, type TableProps } from 'ant-design-vue'
import { deleteUser, listUserVoByPage } from '@/api/userController'
import { formatTime } from '@/utils/time'
import UserAvatar from '@/components/UserAvatar.vue'
import '@/assets/creation.css'
import './admin.css'

type UserRow = API.UserVO & { createTime?: string }

const columns = [
  { title: 'ID', dataIndex: 'id', width: 175 },
  { title: '账号', dataIndex: 'userAccount', width: 135, ellipsis: true },
  { title: '用户名', dataIndex: 'userName', width: 135, ellipsis: true },
  { title: '头像', dataIndex: 'userAvatar', width: 75 },
  { title: '简介', dataIndex: 'userProfile', ellipsis: true },
  { title: '用户角色', dataIndex: 'userRole', width: 96 },
  { title: '创建时间', dataIndex: 'createTime', width: 166 },
  { title: '操作', key: 'action', width: 75 },
]

const emptyFilters = { userAccount: '', userName: '' }
const filters = reactive({ ...emptyFilters })
const query = reactive({ ...emptyFilters, pageNum: 1, pageSize: 10 })
const rows = ref<UserRow[]>([])
const total = ref(0)
const loading = ref(false)
const loadFailed = ref(false)
const deleting = reactive(new Set<number>())
let pending: AbortController | undefined
let unmounted = false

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
    const res = await listUserVoByPage(
      {
        ...query,
        userAccount: query.userAccount || undefined,
        userName: query.userName || undefined,
      },
      { signal: request.signal },
    )
    if (request.signal.aborted) return
    const page = res.data.data
    if (res.data.code !== 0 || !page) throw new Error('加载用户列表失败')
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
    userAccount: filters.userAccount.trim(),
    userName: filters.userName.trim(),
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

async function deleteRecord(record: UserRow) {
  const id = record.id
  if (!id || deleting.has(id)) return
  deleting.add(id)
  try {
    const res = await deleteUser({ id: String(id) })
    if (res.data.code !== 0 || res.data.data === false) {
      message.error(res.data.message || '删除用户失败')
      return
    }
    message.success('用户已删除')
    if (!unmounted) void fetchRows()
  } catch {
    message.error('删除用户失败')
  } finally {
    deleting.delete(id)
  }
}

onMounted(fetchRows)
onBeforeUnmount(() => {
  unmounted = true
  pending?.abort()
})
</script>
