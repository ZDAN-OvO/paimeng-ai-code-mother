<script setup lang="ts">
import { computed, ref, useId } from 'vue'
import MarkdownRenderer from '@/components/MarkdownRenderer.vue'
import { getProcessFoldTitle, type FoldViewModel } from '@/utils/processFold'

const props = defineProps<{
  model: FoldViewModel
  open: boolean
  showDivider: boolean
  restricted?: boolean
}>()
const emit = defineEmits<{ 'update:open': [open: boolean] }>()
const id = useId()
const groups = ref(new Set<string>())
const title = computed(() => getProcessFoldTitle(props.model))

function toggleGroup(id: string) {
  if (groups.value.has(id)) groups.value.delete(id)
  else groups.value.add(id)
}

function stepDescription(step: { summary?: string; status: API.AgentProcessStepStatus }) {
  return step.summary || (step.status === 'failed' ? '执行未完成' : '')
}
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
            <div
              v-else-if="entry.kind === 'single'"
              class="process-step"
              :class="{ 'is-failed': entry.step.status === 'failed' }"
            >
              {{ entry.step.label }}
              <span v-if="stepDescription(entry.step)"> · {{ stepDescription(entry.step) }}</span>
            </div>
            <div v-else class="process-group">
              <button
                type="button"
                class="fold-title group-toggle"
                :aria-expanded="groups.has(entry.id)"
                :aria-controls="id + '-group-' + index"
                @click="toggleGroup(entry.id)"
              >
                {{ entry.label }} <span class="fold-icon" aria-hidden="true" />
              </button>
              <div
                :id="id + '-group-' + index"
                class="fold-panel"
                :class="{ 'is-open': groups.has(entry.id) }"
                :inert="!groups.has(entry.id)"
                :aria-hidden="!groups.has(entry.id)"
              >
                <div class="fold-clip">
                  <div
                    v-for="step in entry.steps"
                    :key="step.id"
                    class="process-step"
                    :class="{ 'is-failed': step.status === 'failed' }"
                  >
                    {{ step.label }}
                    <span v-if="stepDescription(step)"> · {{ stepDescription(step) }}</span>
                  </div>
                </div>
              </div>
            </div>
          </template>
        </div>
      </div>
    </div>
    <div v-if="showDivider" class="process-divider" />
  </div>
</template>

<style scoped>
.agent-process {
  margin: 4px 0 10px;
  color: var(--muted);
  font-size: 13px;
}
.fold-title {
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
.process-toggle:hover {
  color: var(--orange-ink);
}
.fold-title.is-failed,
.process-step.is-failed {
  color: #a33227;
}
.fold-title.is-live::before {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--orange);
  content: '';
}
.fold-icon {
  width: 10px;
  height: 10px;
  display: inline-grid;
  place-items: center;
  color: inherit;
  transition:
    color 0.35s ease,
    transform 0.22s ease;
}
.fold-icon::before {
  width: 5px;
  height: 5px;
  border-top: 1px solid;
  border-right: 1px solid;
  transform: rotate(45deg);
  content: '';
}
.fold-title[aria-expanded='true'] > .fold-icon {
  transform: rotate(90deg);
}
.fold-panel {
  display: grid;
  grid-template-rows: 0fr;
  transition: grid-template-rows 0.22s ease;
}
.fold-panel.is-open {
  grid-template-rows: 1fr;
}
.fold-clip {
  min-height: 0;
  overflow: hidden;
}
.fold-items > * {
  margin-top: 5px;
}
.process-step {
  padding: 2px 0;
  overflow-wrap: anywhere;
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
  .fold-panel,
  .fold-title,
  .fold-icon {
    transition: none;
  }
}
</style>
