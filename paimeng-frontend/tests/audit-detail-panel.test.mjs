import assert from 'node:assert/strict'
import test from 'node:test'
import { h, nextTick, reactive } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createAuditRenderer, loadAuditModule, treeText } from './helpers/audit-components.mjs'

const { default: Panel } = loadAuditModule('components/ProcessStepDetailPanel.vue')
const { default: Fold } = loadAuditModule('components/AgentProcessFold.vue')
const { buildProcessFold } = loadAuditModule('utils/processFold.ts')
const { formatAuditText, parseHighlightedText } = loadAuditModule('utils/auditHighlight.ts')
const step = {
  id: 'step',
  kind: 'tool',
  label: '查看项目内容',
  status: 'completed',
  hasDetail: true,
}
const tool = {
  kind: 'tool',
  toolName: 'readFile',
  arguments: '{"path":"App.vue"}',
  output: null,
  outputFormat: 'text',
}
const renderPanel = (detail, fields) =>
  renderToString(
    h(Panel, {
      step: { ...step, ...fields },
      cached: { status: step.status, detail },
    }),
  )

test('真实审计 SFC 渲染格式化 JSON、复合类名和 Vue 内嵌语言', async () => {
  const output =
    '<script>function greet() { return "hello"; }</script><style>.app { color: red; }</style>'
  const html = await renderPanel({ ...tool, filePath: 'src/App.Vue', outputFormat: 'code', output })
  assert.match(html, /调用参数/)
  assert.match(html, /hljs-attr[^>]*>&quot;path&quot;<\/span>/)
  assert.match(html, /class="language-javascript hljs-title function_">greet<\/span>/)
  assert.match(html, /class="language-css[^"]*"/)
  assert.doesNotMatch(html, /<script\b|<style\b/)
  const truncated = await renderPanel({ ...tool, truncated: true, arguments: '{截断的原文' })
  assert.match(truncated, /\{截断的原文/)
  assert.match(truncated, /部分详情已截断/)
  assert.doesNotMatch(truncated, /hljs-/)
})

test('渲染与复制共用规范化 JSON，源码字面转义仍按原文展示', async () => {
  const output = JSON.stringify([
    { ['键\x1b']: '标题\x1b[31m正文\x00', literal: String.raw`\u001b` },
  ])
  const html = await renderPanel({ ...tool, toolName: 'searchWeb', outputFormat: 'json', output })
  assert.match(html, /标题正文␀/)
  assert.match(html, /键␛/)
  assert.doesNotMatch(html, /\x1b/)
  const { text } = formatAuditText(output, 'json')
  assert.deepEqual(JSON.parse(text), [{ '键␛': '标题正文␀', literal: String.raw`\u001b` }])
  const source = String.raw`const escape = "\u001b[31m";`
  assert.equal(formatAuditText(source, 'code', 'index.js').text, source)
})

test('不符合白名单或嵌套不完整的高亮片段全部回退为原文', () => {
  for (const markup of [
    '<span class="foreign">原文</span>',
    '<span class="language-css other">原文</span>',
    '<span class="hljs-string" onclick="ignored">原文</span>',
    '<span class="hljs-string">原文',
    '原文</span>',
    '<span class="hljs-string">其他文本</span>',
  ]) {
    assert.deepEqual(parseHighlightedText(markup, '原文'), [{ text: '原文' }])
  }
  const source = `<&amp;>"'`
  const markup =
    '<span class="language-javascript"><span class="hljs-string">&lt;&amp;amp;&gt;&quot;&#x27;</span></span>'
  assert.deepEqual(parseHighlightedText(markup, source), [
    { text: source, className: 'language-javascript hljs-string' },
  ])
})

test('源码、网页内容和构建日志只渲染可读文本，无 HTML 或 Markdown 节点', async () => {
  const output = '<script>alert(1)</script><img src=x onerror=alert(1)>[x](javascript:alert(1))'
  for (const html of [
    await renderPanel({ ...tool, toolName: 'fetchWebPage', output }),
    await renderPanel({ ...tool, output, filePath: 'src/index.html', outputFormat: 'code' }),
    await renderPanel({ kind: 'build', stage: 'build', log: output }, { kind: 'build' }),
  ]) {
    assert.doesNotMatch(html, /<(script|img|a)\b/i)
    assert.match(html, /&lt;/)
    assert.match(html, /onerror/)
    assert.match(html, /javascript:alert/)
  }
  const build = await renderPanel(
    { kind: 'build', stage: 'install', log: output },
    { kind: 'build' },
  )
  assert.match(build, /构建阶段.*安装依赖.*构建日志/)
  assert.doesNotMatch(build, /hljs-/)
})

test('访客、旧记录、结束和记忆步骤没有第三层入口', async () => {
  const items = [
    { ...step, toolName: 'readFile', detail: { ...tool, output: '权限外正文' } },
    { ...step, id: 'legacy', toolName: 'writeFile', hasDetail: undefined },
    { ...step, id: 'exit', toolName: 'exit' },
    { ...step, id: 'memory', toolName: 'agentMemory', label: '应用长期记忆' },
  ]
  const model = buildProcessFold(null, { items, title: '正在生成网站' })
  const audit = {
    expandedDetailIds: new Set(['step']),
    stepDetails: new Map([
      [
        'step',
        {
          detail: items[0].detail,
          status: step.status,
        },
      ],
    ]),
  }
  const render = (canViewDetails) =>
    renderToString(h(Fold, { open: true, showDivider: false, model, audit, canViewDetails }))
  const guest = await render(false)
  assert.doesNotMatch(guest, /step-toggle|detail-fold-panel|权限外正文/)
  assert.equal((guest.match(/<button\b/g) ?? []).length, 1)
  const owner = await render(true)
  assert.equal((owner.match(/step-toggle/g) ?? []).length, 1)
  assert.match(owner, /权限外正文/)
})

test('收起后的面板不可聚焦，复制使用展示原文并提供反馈', async (t) => {
  const writes = []
  const { default: AuditedFold } = loadAuditModule(
    'components/AgentProcessFold.vue',
    {},
    {
      navigator: {
        clipboard: {
          writeText: async (text) => {
            writes.push(text)
          },
        },
      },
    },
  )
  const output = '  <main>页面</main>\n'
  const model = buildProcessFold(null, {
    items: [{ ...step, toolName: 'readFile' }],
    title: '准备页面',
  })
  const audit = reactive({
    stepDetails: new Map([['step', { status: step.status, detail: { ...tool, output } }]]),
  })
  const { root, renderer, byClass, findAll } = createAuditRenderer()
  const app = renderer.createApp({
    render: () =>
      h(AuditedFold, { open: true, showDivider: false, model, audit, canViewDetails: true }),
  })
  app.mount(root)
  t.after(() => app.unmount())
  const [toggle] = byClass('step-toggle')
  assert.equal(toggle.tag, 'button')
  assert.equal(toggle.props.type, 'button')
  const [panel] = byClass('detail-fold-panel', root, false)
  assert.equal(panel.props.id, toggle.props['aria-controls'])
  assert.equal(panel.props.inert, true)
  assert.equal(panel.props['aria-hidden'], true)
  toggle.props.onClick()
  await nextTick()
  assert.equal(toggle.props['aria-expanded'], true)
  assert.equal(panel.props.inert, false)
  const [copy] = findAll((node) => node.props['aria-label'] === '复制工具输出')
  await copy.props.onClick()
  await nextTick()
  assert.deepEqual(writes, [output])
  assert.equal(treeText(copy), '已复制')
  toggle.props.onClick()
  await nextTick()
  assert.equal(panel.props.inert, true)
  assert.equal(findAll((node) => node.props['aria-label'] === '复制工具输出').length, 0)
})
