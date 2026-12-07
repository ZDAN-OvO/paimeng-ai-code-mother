<script setup lang="ts">
import { computed, reactive, useId, watch } from 'vue'
import MarkdownRenderer from '@/components/MarkdownRenderer.vue'
import ProcessStepRow from '@/components/ProcessStepRow.vue'
import { visibleProcessDetails, type ProcessAuditState } from '@/utils/processAudit'
import { getProcessFoldTitle, type FoldStep, type FoldViewModel } from '@/utils/processFold'

const props = defineProps<{
  model: FoldViewModel
  open: boolean
  showDivider: boolean
  restricted?: boolean
  audit?: ProcessAuditState
  canViewDetails?: boolean
  loadStepDetail?: (step: FoldStep, retry?: boolean) => void
}>()
const emit = defineEmits<{ 'update:open': [open: boolean] }>()
const id = useId()
const localState = reactive<ProcessAuditState>({})
const state = computed(() => props.audit ?? localState)
const title = computed(() => getProcessFoldTitle(props.model))

function groupIsOpen(steps: readonly { id: string }[]) {
  return steps.some((step) => state.value.expandedGroupIds?.has(step.id))
}

function toggleGroup(steps: readonly { id: string }[]) {
  const groups = (state.value.expandedGroupIds ??= new Set())
  if (groupIsOpen(steps)) {
    for (const step of steps) groups.delete(step.id)
  } else {
    for (const step of steps) groups.add(step.id)
    emit('update:open', true)
  }
}

function toggleDetail(stepId: string) {
  const expanded = (state.value.expandedDetailIds ??= new Set())
  if (expanded.has(stepId)) expanded.delete(stepId)
  else {
    expanded.add(stepId)
    emit('update:open', true)
  }
}

const visibleDetails = computed(() => {
  if (!props.open || !props.canViewDetails || !state.value.messageId) return []
  return visibleProcessDetails(props.model, state.value)
})

watch(
  visibleDetails,
  (steps) => {
    for (const step of steps) props.loadStepDetail?.(step)
  },
  { immediate: true, flush: 'post' },
)
</script>

<template>
  <div class="agent-process">
    <button
      type="button"
      class="fold-title process-toggle"
      :class="{ 'is-live': model.isLive, 'is-failed': model.outcome === 'failed' }"
      :aria-expanded="open"
      :aria-controls="id"
      :aria-label="title"
      @click="emit('update:open', !open)"
    >
      <span :role="model.isLive ? 'status' : undefined">
        {{ title }}
      </span>
      <span class="fold-icon" aria-hidden="true" />
    </button>
    <div
      :id="id"
      class="fold-panel"
      :class="{ 'is-open': open }"
      :inert="!open"
      :aria-hidden="!open"
    >
      <div class="fold-clip">
        <div class="fold-items">
          <template v-for="(entry, index) in model.entries" :key="entry.id">
            <MarkdownRenderer
              v-if="entry.kind === 'reply'"
              :content="entry.text"
              :restricted="restricted"
            />
            <ProcessStepRow
              v-else-if="entry.kind === 'single'"
              :step="entry.step"
              :can-open="Boolean(canViewDetails && entry.step.hasDetail)"
              :open="Boolean(state.expandedDetailIds?.has(entry.id))"
              :cached="state.stepDetails?.get(entry.id)"
              @toggle="toggleDetail(entry.id)"
              @retry="loadStepDetail?.(entry.step, true)"
            />
            <div v-else class="process-group">
              <button
                type="button"
                class="fold-title group-toggle"
                :aria-expanded="groupIsOpen(entry.steps)"
                :aria-controls="id + '-group-' + index"
                @click="toggleGroup(entry.steps)"
              >
                {{ entry.label }} <span class="fold-icon" aria-hidden="true" />
              </button>
              <div
                :id="id + '-group-' + index"
                class="fold-panel"
                :class="{ 'is-open': groupIsOpen(entry.steps) }"
                :inert="!groupIsOpen(entry.steps)"
                :aria-hidden="!groupIsOpen(entry.steps)"
              >
                <div class="fold-clip">
                  <ProcessStepRow
                    v-for="step in entry.steps"
                    :key="step.id"
                    :step="step"
                    :can-open="Boolean(canViewDetails && step.hasDetail)"
                    :open="Boolean(state.expandedDetailIds?.has(step.id))"
                    :cached="state.stepDetails?.get(step.id)"
                    @toggle="toggleDetail(step.id)"
                    @retry="loadStepDetail?.(step, true)"
                  />
                </div>
              </div>
            </div>
          </template>
        </div>
      </div>
    </div>
    <p v-if="open && model.truncated" class="process-truncated">部分过程记录已截断</p>
    <div v-if="showDivider" class="process-divider" />
  </div>
</template>

<style scoped>
.agent-process {
  margin: 4px 0 10px;
  color: var(--muted);
  font-size: 13px;
}
.agent-process :deep(.fold-title) {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 22px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--muted);
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: color 0.35s ease;
}
.fold-title.is-live,
.process-toggle:hover,
.agent-process :deep(.group-toggle:hover),
.agent-process :deep(.step-toggle:hover:not(.is-failed)) {
  color: var(--orange-ink);
}
.fold-title.is-failed,
.agent-process :deep(.process-step.is-failed) {
  color: #a33227;
}
.fold-title.is-live::before {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--orange);
  content: '';
}
.agent-process :deep(.fold-title:focus-visible) {
  outline: 2px solid var(--orange-ink);
  outline-offset: 2px;
}
.agent-process :deep(.fold-icon) {
  width: 10px;
  height: 10px;
  display: inline-grid;
  place-items: center;
  flex: none;
  color: inherit;
  transition:
    color 0.35s ease,
    transform 0.22s ease;
}
.agent-process :deep(.fold-icon::before) {
  width: 5px;
  height: 5px;
  border-top: 1px solid;
  border-right: 1px solid;
  transform: rotate(45deg);
  content: '';
}
.agent-process :deep(.fold-title[aria-expanded='true'] > .fold-icon) {
  transform: rotate(90deg);
}
.agent-process :deep(.fold-panel) {
  display: grid;
  grid-template-rows: 0fr;
  grid-template-columns: minmax(0, 1fr);
  transition: grid-template-rows 0.22s ease;
}
.agent-process :deep(.fold-panel.is-open) {
  grid-template-rows: 1fr;
}
.agent-process :deep(.fold-clip) {
  min-height: 0;
  min-width: 0;
  overflow: hidden;
}
.fold-items > * {
  margin-top: 5px;
}
.agent-process :deep(.process-step) {
  padding: 2px 0;
  overflow-wrap: anywhere;
}
.process-truncated {
  margin: 4px 0 0;
  font-size: 12px;
}
.process-divider {
  margin-top: 10px;
  border-top: 1px solid var(--line);
}
@media (max-width: 480px) {
  .process-divider {
    margin-top: 12px;
  }
}
@media (prefers-reduced-motion: reduce) {
  .agent-process :deep(.fold-panel),
  .agent-process :deep(.fold-title),
  .agent-process :deep(.fold-icon) {
    transition: none;
  }
}
</style>
