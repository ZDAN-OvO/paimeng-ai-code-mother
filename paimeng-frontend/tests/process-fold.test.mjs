import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import { compileScript, parse } from '@vue/compiler-sfc'
import ts from 'typescript'
import { createRenderer, effectScope, h, nextTick, reactive } from 'vue'

const require = createRequire(import.meta.url)
function load(path, imports = {}, globals = {}) {
  const source = readFileSync(new URL('../src/' + path, import.meta.url), 'utf8').replaceAll(
    'import.meta.env',
    'environment',
  )
  const code = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2021 },
  }).outputText
  const exports = {}
  new Function('require', 'exports', ...Object.keys(globals), code)(
    (id) => imports[id] ?? require(id),
    exports,
    ...Object.values(globals),
  )
  return exports
}

const { applyProcessStatus, buildProcessFold, formatProcessDuration } = load('utils/processFold.ts')
const record = (items) => ({
  version: 1,
  startedAt: '2026-11-29T02:00:00Z',
  finishedAt: '2026-11-29T02:00:26Z',
  durationMs: 26_120,
  outcome: 'success',
  items,
})

test('过程按稳定 itemId 原位归并，只将连续同类调用合并为第二层', () => {
  const items = []
  const apply = (phase, itemId, payload = {}) =>
    applyProcessStatus(items, { taskId: 'task', phase, itemId, ...payload }, '777-0')
  assert.equal(
    apply('tool_running', 'tc-1', { toolName: 'writeFile', target: 'src/main.ts' }),
    '正在写入页面内容',
  )
  apply('tool_running', 'tc-2', { toolName: 'modifyFile' })
  apply('tool_completed', 'tc-1', { summary: '文件写入成功：src/main.ts' })
  apply('process_reply', 'reply-1', { text: '下一步检查预览。' })
  apply('tool_completed', 'tc-3', { toolName: 'searchWeb', summary: '找到 3 项' })
  apply('tool_failed', 'tc-4', { toolName: 'fetchWebPage', summary: '该网页暂不可用' })
  apply('building', 'bld-1', { attempt: 1, status: 'running' })
  apply('building', 'bld-1', { status: 'completed', summary: '构建成功' })
  apply('tool_completed', 'tc-5', { toolName: 'searchWeb', summary: '读取资料' })
  apply('tool_running', 'tc-6', { toolName: 'searchImages' })
  assert.deepEqual(
    items.map(({ id }) => id),
    ['tc-1', 'tc-2', 'reply-1', 'tc-3', 'tc-4', 'bld-1', 'tc-5', 'tc-6'],
  )
  assert.equal(items[0].target, 'src/main.ts')
  assert.equal(items[0].status, 'completed')
  assert.equal(items[5].status, 'completed')
  assert.equal(items[5].attempt, 1)

  const live = buildProcessFold(undefined, { items, title: '正在查找配图' })
  assert.equal(live.isLive, true)
  assert.equal(live.liveTitle, '正在查找配图')
  assert.deepEqual(
    live.entries.map(({ kind }) => kind),
    ['group', 'reply', 'group', 'single', 'single', 'single'],
  )
  assert.deepEqual(
    live.entries[0].steps.map(({ id, summary }) => [id, summary]),
    [
      ['tc-1', '文件写入成功'],
      ['tc-2', undefined],
    ],
  )
  assert.equal(live.entries[2].steps[1].summary, '该网页暂不可用')
  assert.equal(live.entries[2].steps[1].status, 'failed')
  assert.deepEqual(buildProcessFold(record(items)).entries, live.entries)
})

test('记忆步骤重复到达时原位更新，实时与保存过程都使用记忆标签和服务端说明', () => {
  const items = []
  const event = { taskId: 'task', itemId: 'memory-1', toolName: 'agentMemory', label: '应用长期记忆' }
  const title = applyProcessStatus(items, { ...event, phase: 'tool_running', summary: '已暂存' }, '10-1')
  assert.equal(title, '正在处理应用长期记忆')
  const result = { ...event, phase: 'tool_completed', summary: '合并 · 已保存' }
  applyProcessStatus(items, result, '10-2')
  applyProcessStatus(items, result, '10-3')
  applyProcessStatus(items, {
    ...result, itemId: 'memory-2', label: '个人偏好', summary: '忘记 · 已保存',
  }, '10-4')

  const saved = buildProcessFold(record(items))
  assert.deepEqual(saved.entries, buildProcessFold(undefined, { items, title }).entries)
  assert.equal(saved.entries.length, 1)
  const [group] = saved.entries
  assert.equal(group.label, '处理 2 项长期记忆')
  assert.deepEqual(group.steps.map(({ id, label, summary }) => [id, label, summary]), [
    ['memory-1', '处理应用长期记忆', '合并 · 已保存'],
    ['memory-2', '处理个人偏好', '忘记 · 已保存'],
  ])
})

test('权威终态覆盖本地过程，旧历史只显示 Markdown 正文，用时舍去不足一秒部分', () => {
  assert.equal(buildProcessFold(null), undefined)
  const saved = record([{ id: 'reply-final', kind: 'reply', text: '已核对' }])
  const view = buildProcessFold(saved, {
    items: [{ id: 'reply-stream', kind: 'reply', text: '已丢弃的回放' }],
    title: '正在规划网站',
  })
  assert.equal(view.isLive, false)
  assert.equal(view.durationMs, 26_120)
  assert.deepEqual(view.entries, saved.items)
  assert.equal(formatProcessDuration(0), '用时不足 1 秒')
  assert.equal(formatProcessDuration(999), '用时不足 1 秒')
  assert.equal(formatProcessDuration(view.durationMs), '用时 26 秒')
  assert.equal(formatProcessDuration(60_000), '用时 1 分钟')
  assert.equal(formatProcessDuration(62_300), '用时 1 分 2 秒')
})

test('折叠组件按下方可见内容画横线，并标出组内工具、构建和终态失败', async () => {
  const source = readFileSync(new URL('../src/components/AgentProcessFold.vue', import.meta.url), 'utf8')
  const script = compileScript(parse(source).descriptor, { id: 'fold', inlineTemplate: true })
  const code = ts.transpileModule(script.content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2021 },
  }).outputText
  const exports = {}
  new Function('require', 'exports', code)((id) => {
    if (id === '@/components/MarkdownRenderer.vue') return { default: { render: () => null } }
    if (id === '@/utils/processFold') return load('utils/processFold.ts')
    return require(id)
  }, exports)

  const node = (tag, text = '') => ({ tag, text, children: [], props: {} })
  const renderer = createRenderer({
    createElement: node,
    createText: (text) => node('#text', text),
    createComment: (text) => node('#comment', text),
    insert(child, parent, anchor) {
      child.parent = parent
      if (anchor) parent.children.splice(parent.children.indexOf(anchor), 0, child)
      else parent.children.push(child)
    },
    remove(child) { child.parent.children.splice(child.parent.children.indexOf(child), 1) },
    parentNode: (child) => child.parent,
    nextSibling: (child) => child.parent.children[child.parent.children.indexOf(child) + 1],
    setElementText: (child, text) => { child.text = text },
    setText: (child, text) => { child.text = text },
    patchProp: (child, key, _previous, value) => { child.props[key] = value },
  })
  const items = [
    { id: 'tool-1', kind: 'tool', toolName: 'writeFile', status: 'completed' },
    { id: 'tool-2', kind: 'tool', toolName: 'modifyFile', status: 'failed', summary: '找不到文件' },
    { id: 'build-1', kind: 'build', status: 'failed', summary: '构建超时' },
  ]
  const state = reactive({
    model: buildProcessFold(undefined, { items, title: '正在更新页面' }),
    open: true,
    showDivider: false,
  })
  const root = node('root')
  renderer.createApp({
    render: () => h(exports.default, { ...state, 'onUpdate:open': (open) => { state.open = open } }),
  }).mount(root)
  const byClass = (name, parent = root) => parent.children.flatMap((child) => [
    ...(child.props.class?.split(' ').includes(name) ? [child] : []),
    ...byClass(name, child),
  ])

  const [toggle] = byClass('process-toggle')
  assert.equal(toggle.props['aria-expanded'], true)
  assert.equal(byClass('process-divider').length, 0)
  const [group] = byClass('group-toggle')
  assert.equal(group.props['aria-expanded'], false)
  group.props.onClick()
  await nextTick()
  assert.equal(group.props['aria-expanded'], true)
  assert.equal(byClass('is-failed').length, 2)
  assert.ok(!group.props.class.includes('is-failed'))
  const failedText = byClass('is-failed').map((step) => step.children.map(({ text }) => text).join(''))
  assert.match(failedText.join(' '), /找不到文件.*构建超时/)

  toggle.props.onClick()
  state.showDivider = true
  state.model = buildProcessFold({ ...record(items), outcome: 'failed' })
  await nextTick()
  assert.equal(toggle.props['aria-expanded'], false)
  assert.equal(toggle.props['aria-label'], '执行失败，用时 26 秒')
  assert.ok(toggle.props.class.includes('is-failed'))
  assert.equal(byClass('process-divider').length, 1)
  state.model = buildProcessFold({ ...record(items), outcome: 'cancelled' })
  await nextTick()
  assert.equal(toggle.props['aria-label'], '已停止，用时 26 秒')
  assert.ok(!toggle.props.class.includes('is-failed'))
})

test('上传校验与并发受限，文本粘贴保留，失败重试及 ObjectURL 释放', async () => {
  const upload = []
  const warnings = []
  const createdUrls = []
  const revokedUrls = []
  const { useImageAttachments } = load(
    'composables/useImageAttachments.ts',
    {
      '@/api/appTaskController': {
        uploadChatImage: (file, signal) =>
          new Promise((resolve) => upload.push({ file, signal, resolve })),
      },
    },
    {
      URL: {
        createObjectURL(file) {
          const url = 'blob:' + file.name
          createdUrls.push(url)
          return url
        },
        revokeObjectURL: (url) => revokedUrls.push(url),
      },
    },
  )
  const scope = effectScope()
  const model = scope.run(() => useImageAttachments((notice) => warnings.push(notice)))
  const image = (name, file = 'image') => new File([file], name, { type: 'image/png' })
  model.paste({
    clipboardData: { files: [], getData: () => '文字' },
    preventDefault: assert.fail,
  })
  model.addFiles([
    image('too-large.png', new Uint8Array(5 * 1024 * 1024 + 1)),
    new File(['text'], 'text.txt', { type: 'text/plain' }),
    ...Array.from({ length: 21 }, (_, i) => image('image-' + i + '.png')),
  ])
  assert.match(warnings[0], /5MB.*PNG.*20 张/)
  assert.equal(model.images.value.length, 20)
  assert.equal(upload.length, 3)

  upload[0].resolve({ data: { code: 123, message: '后端拒绝图片' } })
  await new Promise(setImmediate)
  assert.equal(model.images.value[0].status, 'error')
  assert.equal(model.hasError.value, true)
  assert.equal(model.images.value[0].error, '后端拒绝图片')
  assert.equal(upload.length, 4)
  model.retry(model.images.value[0].key)
  upload[1].resolve({
    data: {
      code: 0,
      data: {
        id: '91',
        url: '/api/app/chat/images/91/content',
        mimeType: 'image/png',
        sizeBytes: 9,
        width: 10,
        height: 10,
      },
    },
  })
  await new Promise(setImmediate)
  assert.equal(upload[4].file.name, 'image-0.png')
  assert.deepEqual(model.readyImageIds.value, ['91'])
  model.remove(model.images.value[2].key)
  assert.equal(upload[2].signal.aborted, true)
  assert.deepEqual(revokedUrls, ['blob:image-2.png'])
  scope.stop()
  assert.deepEqual(new Set(revokedUrls), new Set(createdUrls))
  assert.equal(createdUrls.length, revokedUrls.length)
  assert.ok(upload.slice(2).every(({ signal }) => signal.aborted))
})

test('附件地址兼容绝对域和相对代理，预览按独立主机解析并保留 Vue dist 规则', () => {
  const page = 'http://localhost:5173'
  const env = (environment) =>
    load(
      'config/env.ts',
      {
        '@/utils/codeGenTypes.ts': { CodeGenTypeEnum: { VUE_PROJECT: 'vue_project' } },
      },
      { environment, window: { location: { origin: page } } },
    )
  const stablePath = '/api/app/chat/images/1900000000000000001/content'
  const relative = env({ VITE_API_BASE_URL: '/api' })
  assert.equal(relative.resolveAttachmentUrl(stablePath), page + stablePath)
  assert.equal(
    relative.getStaticPreviewUrl('vue_project', '123'),
    'http://127.0.0.1:8123/api/static/vue_project_123/dist/index.html',
  )
  const absolute = env({
    VITE_API_BASE_URL: 'https://api.example.test/api/',
    VITE_STATIC_BASE_URL: 'https://preview.example.test/api/static/',
  })
  assert.equal(absolute.resolveAttachmentUrl(stablePath), 'https://api.example.test' + stablePath)
  assert.equal(
    absolute.getStaticPreviewUrl('html', '123'),
    'https://preview.example.test/api/static/html_123/',
  )
  assert.equal(absolute.getStaticPreviewUrl('html', '123', 'https://preview.example.test:8000'), '')
  const sameHost = env({
    VITE_API_BASE_URL: 'https://api.example.test:8888/api',
    VITE_STATIC_BASE_URL: 'https://api.example.test:9999/api/static',
  })
  assert.equal(sameHost.getStaticPreviewUrl('html', '123'), '')
  for (const invalid of [
    'https://foreign.test' + stablePath,
    '//foreign.test' + stablePath,
    stablePath + '?signature=sample',
    '/app/chat/images/123/content',
  ])
    assert.throws(() => absolute.resolveAttachmentUrl(invalid), /图片地址无效/)
})

test('图片通过带凭据的受限 fetch 读取，缩略图的并发队列在卸载时取消', async () => {
  const requests = []
  const { fetchAttachment, loadAttachmentThumbnail } = load(
    'utils/attachmentPreview.ts',
    {
      '@/config/env': { resolveAttachmentUrl: (path) => 'https://api.example.test' + path },
    },
    {
      fetch: (url, options) => new Promise((resolve) => requests.push({ url, options, resolve })),
    },
  )
  const image = { width: 80, height: 80, url: '/api/app/chat/images/31/content' }
  const controllers = Array.from({ length: 6 }, () => new AbortController())
  const pending = controllers.map(({ signal }) => loadAttachmentThumbnail(image, signal))
  assert.equal(requests.length, 3)
  assert.equal(requests[0].url, 'https://api.example.test/api/app/chat/images/31/content')
  assert.equal(requests[0].options.credentials, 'include')
  assert.equal(requests[0].options.mode, 'cors')
  assert.equal(requests[0].options.redirect, 'error')
  controllers.slice(3).forEach((controller) => controller.abort())
  for (const request of requests)
    request.resolve(new Response('image', { headers: { 'Content-Type': 'image/png' } }))
  const images = await Promise.all(pending)
  assert.deepEqual(
    images.map((blob) => blob?.type),
    ['image/png', 'image/png', 'image/png', undefined, undefined, undefined],
  )
  assert.equal(requests.length, 3)

  const rejected = fetchAttachment(image.url, new AbortController().signal)
  requests[3].resolve(new Response('untrusted', { headers: { 'Content-Type': 'text/html' } }))
  await assert.rejects(rejected, /图片格式无效/)
})
