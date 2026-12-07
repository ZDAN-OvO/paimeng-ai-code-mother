<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { copyAuditText, formatAuditText } from '@/utils/auditHighlight'
import type { CachedStepDetail } from '@/utils/processAudit'
import type { FoldStep } from '@/utils/processFold'

const props = defineProps<{ step: FoldStep; cached?: CachedStepDetail }>()
const emit = defineEmits<{ retry: [] }>()
const stageNames = {
  install: '安装依赖',
  build: '构建产物',
  workspace: '检查工作区',
  container: '检查构建环境',
}
const detail = computed(() => props.cached?.detail)
const emptyResult = computed(() => {
  if (props.step.status === 'running') return '执行中'
  if (props.step.status === 'cancelled') return '已停止'
  return props.step.kind === 'tool' ? '无输出' : '无日志'
})
const blocks = computed(() => {
  const data = detail.value
  if (props.step.kind === 'build') {
    const build = data?.kind === 'build' ? data : undefined
    return [
      {
        label: '构建阶段',
        content: build?.stage ? formatAuditText(stageNames[build.stage], 'text') : null,
      },
      {
        label: '构建日志',
        content: build?.log == null ? null : formatAuditText(build.log, 'text'),
      },
    ]
  }
  const tool = data?.kind === 'tool' ? data : undefined
  return [
    { label: '调用参数', content: tool ? formatAuditText(tool.arguments, 'json') : null },
    {
      label: '工具输出',
      content:
        tool?.output == null || props.step.status === 'cancelled'
          ? null
          : formatAuditText(tool.output, tool.outputFormat ?? 'text', tool.filePath),
    },
  ]
})
const copyFeedback = ref<{ label: string; text: string; success: boolean }>()
let copyTimer: ReturnType<typeof setTimeout> | undefined
let copyAttempt = 0

async function copy(label: string, text: string) {
  const attempt = ++copyAttempt
  let success = false
  try {
    await copyAuditText(text)
    success = true
  } catch {
    // 保留可选中文本，以便手动复制。
  }
  if (attempt !== copyAttempt) return
  clearTimeout(copyTimer)
  copyFeedback.value = { label, text, success }
  copyTimer = setTimeout(() => {
    copyFeedback.value = undefined
  }, 1500)
}

onBeforeUnmount(() => {
  copyAttempt++
  clearTimeout(copyTimer)
})
</script>

<template>
  <div class="process-step-detail">
    <p v-if="cached?.request === 'denied'" class="detail-status" role="status">
      无权查看详情 <button type="button" class="detail-action" @click="emit('retry')">重试</button>
    </p>
    <template v-else>
      <p v-if="cached?.request === 'loading'" class="detail-status" role="status">正在加载详情</p>
      <p v-else-if="cached?.request === 'error'" class="detail-status" role="status">
        详情加载失败
        <button type="button" class="detail-action" @click="emit('retry')">重试</button>
      </p>
      <p v-else-if="!detail" class="detail-status" role="status">详情待同步</p>
      <div v-for="(block, index) in blocks" :key="block.label" class="detail-block">
        <div class="detail-heading">
          <strong>{{ block.label }}</strong>
          <button
            type="button"
            class="detail-action"
            :aria-label="'复制' + block.label"
            :disabled="!block.content"
            @click="block.content && copy(block.label, block.content.text)"
          >
            {{
              copyFeedback &&
              copyFeedback.label === block.label &&
              copyFeedback.text === block.content?.text
                ? copyFeedback.success
                  ? '已复制'
                  : '复制失败'
                : '复制'
            }}
          </button>
        </div>
        <pre
          v-if="block.content"
          tabindex="0"
          :aria-label="block.label"
        ><code><template v-for="(token, tokenIndex) in block.content.tokens" :key="tokenIndex"><span v-if="token.className" :class="token.className">{{ token.text }}</span><template v-else>{{ token.text }}</template></template></code></pre>
        <p v-else-if="detail" class="detail-status">
          {{ index === 0 && step.status !== 'running' ? '未记录阶段' : emptyResult }}
        </p>
      </div>
      <p v-if="detail?.truncated" class="detail-status">部分详情已截断</p>
    </template>
  </div>
</template>

<style scoped>
.process-step-detail {
  min-width: 0;
  margin: 4px 0;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--slot);
  color: var(--ink);
}
.detail-block + .detail-block {
  margin-top: 8px;
}
.detail-heading {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}
.detail-heading strong {
  font-weight: 600;
}
.detail-action {
  padding: 1px 4px;
  border: 0;
  border-radius: 3px;
  background: transparent;
  color: var(--orange-ink);
  font: inherit;
  cursor: pointer;
}
.detail-action:disabled {
  color: var(--muted);
  opacity: 0.65;
  cursor: default;
}
.detail-action:focus-visible,
pre:focus-visible {
  outline: 2px solid var(--orange-ink);
  outline-offset: 1px;
}
.detail-status {
  margin: 3px 0;
  color: var(--muted);
  font-size: 12px;
}
pre {
  max-height: 12rem;
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  margin: 4px 0 0;
  padding: 5px 6px;
  border-radius: 3px;
  background: var(--white);
  line-height: 1.5;
  tab-size: 2;
}
code {
  font-family: ui-monospace, Consolas, monospace;
  font-size: 12px;
}
</style>
