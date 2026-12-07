<script setup lang="ts">
import { computed, ref, useId, watch } from 'vue'
import ProcessStepDetailPanel from '@/components/ProcessStepDetailPanel.vue'
import type { CachedStepDetail } from '@/utils/processAudit'
import type { FoldStep } from '@/utils/processFold'

const props = defineProps<{
  step: FoldStep
  canOpen: boolean
  open: boolean
  cached?: CachedStepDetail
}>()
const emit = defineEmits<{ toggle: []; retry: [] }>()
const id = useId()
const opened = ref(false)
watch(
  () => props.open,
  (open) => {
    if (open) opened.value = true
  },
  { immediate: true },
)

const description = computed(() => {
  if (props.step.status === 'cancelled') return '已停止'
  return props.step.summary || (props.step.status === 'failed' ? '执行未完成' : '')
})
</script>

<template>
  <div class="process-step-row">
    <component
      :is="canOpen ? 'button' : 'div'"
      :type="canOpen ? 'button' : undefined"
      class="process-step"
      :class="{ 'fold-title step-toggle': canOpen, 'is-failed': step.status === 'failed' }"
      :aria-expanded="canOpen ? open : undefined"
      :aria-controls="canOpen ? id : undefined"
      @click="canOpen && emit('toggle')"
    >
      <span
        >{{ step.label }}<template v-if="description"> · {{ description }}</template></span
      >
      <span v-if="canOpen" class="fold-icon" aria-hidden="true" />
    </component>
    <div
      v-if="canOpen"
      :id="id"
      class="fold-panel detail-fold-panel"
      :class="{ 'is-open': open }"
      :inert="!open"
      :aria-hidden="!open"
    >
      <div class="fold-clip">
        <ProcessStepDetailPanel
          v-if="opened"
          :step="step"
          :cached="cached"
          @retry="emit('retry')"
        />
      </div>
    </div>
  </div>
</template>
