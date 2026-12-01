<template>
  <a-modal
    v-model:open="visible"
    title="应用详情"
    :footer="null"
    width="min(500px, calc(100vw - 32px))"
  >
    <div class="app-detail-content">
      <!-- 应用基础信息 -->
      <div class="app-basic-info">
        <div class="info-item">
          <span class="info-label">创建者：</span>
          <UserInfo :user="app?.user" size="small" />
        </div>
        <div class="info-item">
          <span class="info-label">创建时间：</span>
          <span>{{ formatTime(app?.createTime) }}</span>
        </div>
        <div class="info-item">
          <span class="info-label">生成类型：</span>
          <a-tag v-if="app?.codeGenType" class="detail-tag">
            {{ formatCodeGenType(app.codeGenType) }}
          </a-tag>
          <span v-else>未知类型</span>
        </div>
      </div>

      <!-- 作品所有者的操作 -->
      <div v-if="showActions" class="app-actions">
        <a-space>
          <a-button type="primary" class="paimeng-button-primary" @click="handleEdit">
            <template #icon>
              <EditOutlined />
            </template>
            编辑应用
          </a-button>
          <a-popconfirm
            title="确定要删除这个应用吗？"
            @confirm="handleDelete"
            ok-text="确定"
            cancel-text="取消"
          >
            <a-button danger>
              <template #icon>
                <DeleteOutlined />
              </template>
              删除
            </a-button>
          </a-popconfirm>
        </a-space>
      </div>
    </div>
  </a-modal>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { EditOutlined, DeleteOutlined } from '@ant-design/icons-vue'
import UserInfo from './UserInfo.vue'
import { formatTime } from '@/utils/time'
import { formatCodeGenType } from '@/utils/codeGenTypes.ts'

interface Props {
  open: boolean
  app?: API.AppVO
  showActions?: boolean
}

interface Emits {
  (e: 'update:open', value: boolean): void

  (e: 'edit'): void

  (e: 'delete'): void
}

const props = withDefaults(defineProps<Props>(), {
  showActions: false,
})

const emit = defineEmits<Emits>()

const visible = computed({
  get: () => props.open,
  set: (value) => emit('update:open', value),
})

const handleEdit = () => {
  if (props.showActions) emit('edit')
}

const handleDelete = () => {
  if (props.showActions) emit('delete')
}
</script>

<style scoped>
.app-detail-content {
  padding: 8px 0;
}

.app-basic-info {
  margin-bottom: 24px;
}

.info-item {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
}

.info-label {
  width: 80px;
  color: var(--muted, #6b7280);
  font-size: 14px;
  flex-shrink: 0;
}

.detail-tag {
  border-color: var(--line, #e7e5e0);
  background: var(--slot, #f3f2ef);
  color: var(--muted, #6b7280);
}

.app-actions {
  padding-top: 16px;
  border-top: 1px solid var(--line, #e7e5e0);
}
</style>
