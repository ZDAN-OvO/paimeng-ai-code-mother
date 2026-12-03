<script setup lang="ts">
import type { DeployConfirmation } from '@/composables/useVersionedDeployment'

defineProps<{ confirmation: DeployConfirmation }>()
defineEmits<{
  close: []
  reopen: []
  retry: []
  publish: []
}>()
</script>

<template>
  <a-modal
    :open="true"
    title="确认部署"
    :closable="confirmation.phase !== 'publishing'"
    :keyboard="confirmation.phase !== 'publishing'"
    :mask-closable="false"
    @cancel="$emit('close')"
  >
    <dl class="deploy-confirmation-details">
      <dt>版本</dt>
      <dd>
        <code>{{ confirmation.target.commitId }}</code>
      </dd>
      <dt>预览地址</dt>
      <dd>
        <a :href="confirmation.target.url" target="_blank" rel="noopener noreferrer">
          {{ confirmation.target.url }}
        </a>
      </dd>
      <template v-if="confirmation.expiresAt">
        <dt>确认有效期</dt>
        <dd>
          <time :datetime="confirmation.expiresAt">
            {{ new Date(confirmation.expiresAt).toLocaleString() }}
          </time>
        </dd>
      </template>
    </dl>
    <p v-if="confirmation.feedback" role="status">{{ confirmation.feedback }}</p>
    <template #footer>
      <a-button :disabled="confirmation.phase === 'publishing'" @click="$emit('close')">
        {{ confirmation.phase === 'expired' ? '关闭' : '取消' }}
      </a-button>
      <a-button v-if="confirmation.phase === 'expired'" type="primary" @click="$emit('reopen')">
        打开原预览
      </a-button>
      <a-button v-else-if="confirmation.phase === 'error'" type="primary" @click="$emit('retry')">
        重试获取确认
      </a-button>
      <a-button
        v-else
        type="primary"
        :disabled="confirmation.phase !== 'ready'"
        :loading="confirmation.phase === 'loading' || confirmation.phase === 'publishing'"
        @click="$emit('publish')"
      >
        {{ confirmation.retry ? '重试发布' : '确认发布' }}
      </a-button>
    </template>
  </a-modal>
</template>

<style scoped>
.deploy-confirmation-details {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 8px 16px;
  margin-block: 16px;
}
.deploy-confirmation-details dt {
  font-weight: 600;
}
.deploy-confirmation-details dd {
  margin: 0;
  overflow-wrap: anywhere;
}
</style>
