import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import { compileScript, compileTemplate, parse } from '@vue/compiler-sfc'
import { AxiosError } from 'axios'
import ts from 'typescript'
import * as Vue from 'vue'
import { createAuditRenderer, loadAuditModule, treeText } from './helpers/audit-components.mjs'

const require = createRequire(import.meta.url)
const { createRenderer, h, reactive } = Vue
const transpile = (source) =>
  ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2021 },
  }).outputText
const readTypeScript = (filename) =>
  transpile(readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8'))
const readComponent = (filename) => {
  const file = new URL('../src/' + filename, import.meta.url)
  const script = compileScript(parse(readFileSync(file, 'utf8')).descriptor, { id: filename })
  return transpile(script.content)
}
const pageCode = readComponent('pages/app/AppChatPage.vue')
const workspaceTemplate = (() => {
  const filename = 'pages/app/AppChatPage.vue'
  const { descriptor } = parse(readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8'))
  const script = compileScript(descriptor, { id: filename })
  const result = compileTemplate({
    source: descriptor.template.content,
    filename,
    id: filename,
    compilerOptions: { bindingMetadata: script.bindings },
  })
  assert.deepEqual(result.errors, [])
  return transpile(result.code)
})()
const homeCode = readComponent('pages/HomePage.vue')
const taskApiCode = readTypeScript('api/appTaskController.ts')
const workspaceApiCode = readTypeScript('api/workspaceStatus.ts')
const historyApiCode = readTypeScript('api/chatHistoryController.ts')
const editorCode = readTypeScript('utils/visualEditor.ts')
const attachmentsCode = readTypeScript('composables/useImageAttachments.ts')
const processCode = readTypeScript('utils/processFold.ts')
const auditCode = readTypeScript('utils/processAudit.ts')

const appId = '1900000000000000059'
const time = '2026-11-25T21:32:01'
const preview = `http://preview.test/api/static/html_${appId}/`
const initialPrompt = '生成一张预约页面'
const row = (id, messageType, message) => ({
  id: String(id),
  appId,
  userId: '456',
  createTime: time,
  messageType,
  message,
})
const oldHistory = [row(2, 'ai', '旧预览已交付'), row(1, 'user', '创建网站')]
const active = (taskId, status = 'running') => ({
  taskId,
  appId,
  status,
  resultCommitted: ['succeeded', 'failed', 'cancelled'].includes(status),
  streamAvailable: status === 'running' || status === 'committing',
})
const response = (data) => ({ data: { code: 0, data } })
const workspaceStatus = (overrides = {}) => ({
  repositoryState: 'ready',
  headCommit: { shortHash: 'abc1234', message: '已有版本' },
  hasUncommitted: false,
  stashCount: 0,
  hasActiveTask: false,
  writerPending: false,
  deployable: true,
  reasonCode: null,
  ...overrides,
})
const flush = () => new Promise((resolve) => setImmediate(resolve))

function evaluate(code, imports, globals = {}) {
  const exports = {}
  const load = (id) => (Object.hasOwn(imports, id) ? imports[id] : require(id))
  new Function('require', 'exports', ...Object.keys(globals), code)(
    load,
    exports,
    ...Object.values(globals),
  )
  return exports
}

// 运行实际的聊天组件状态和 API 包装，替换页面外壳、网络请求和 EventSource。
function mountChat(t, server) {
  const streams = []
  const notices = []
  const timers = new Map()
  const browser = new EventTarget()
  const previewRequests = []
  const route = reactive({ params: { id: server.routeId ?? appId } })
  const user = reactive({ loginUser: server.user ?? { id: 456 } })
  const browserHistory = {
    state: server.routerState,
    replaceState(state) { browserHistory.state = state },
  }
  const requests = []
  const request = async (url, config = {}) => {
    requests.push({ url, ...config })
    if (url === '/app/chat/tasks/active') {
      const task = await server.active(config.params.appId)
      return task?.data ? task : response(task)
    }
    if (url === '/app/workspace/status') {
      const status = server.workspace ? await server.workspace(config) : workspaceStatus()
      return status?.data ? status : response(status)
    }
    if (url === '/app/chat/tasks') {
      const result = await server.submit(config.data)
      return result?.data ? result : response(result)
    }
    if (/\/tasks\/[^/]+\/cancel$/.test(url)) {
      return server.cancel(url.split('/').at(-2), config)
    }
    if (url === '/app/chat/images/upload') return server.upload(config.data.get('file'), config)
    if (url.includes('/process-steps/')) {
      const [, messageId, stepId] = /\/messages\/([^/]+)\/process-steps\/([^/]+)$/.exec(url)
      return server.detail(messageId, decodeURIComponent(stepId), config)
    }
    if (url.startsWith('/chatHistory/app/')) {
      const result = await server.history(config.params, url.split('/').at(-1))
      return Array.isArray(result) ? response({ records: result }) : result
    }
    throw new Error(`未模拟的请求 ${url}`)
  }
  request.get = (url, config) => request(url, { ...config, method: 'GET' })
  request.post = (url, data, config) => request(url, { ...config, method: 'POST', data })
  request.defaults = { baseURL: 'http://test/api/' }
  const env = {
    API_BASE_URL: request.defaults.baseURL,
    getDeployBaseUrl: () => server.deployBase?.() ?? 'https://publish.test',
    getDeployUrl: (key) => `https://publish.test/${key}`,
    getStaticPreviewUrl: (type, id) =>
      `http://preview.test/api/static/${type}_${id}/` + (type === 'vue_project' ? 'dist/index.html' : ''),
  }
  const taskApi = evaluate(taskApiCode, { '@/request': { default: request }, '@/config/env': env })
  const workspaceApi = evaluate(workspaceApiCode, { '@/request': { default: request } })
  const historyApi = evaluate(historyApiCode, { '@/request': { default: request } })

  class FakeEventSource extends EventTarget {
    static CONNECTING = 0
    static CLOSED = 2
    readyState = 1

    constructor(url, { withCredentials }) {
      super()
      this.url = new URL(url)
      assert.equal(withCredentials, true)
      streams.push(this)
    }

    close() {
      this.readyState = FakeEventSource.CLOSED
    }

    emit(type, lastEventId, payload) {
      this.dispatchEvent(new MessageEvent(type, { lastEventId, data: JSON.stringify(payload) }))
    }

    disconnect(state) {
      this.readyState = state
      this.onerror()
    }
  }

  const plainComponent = { render: () => null }
  const passthrough = (tag) => (_props, { attrs, slots }) =>
    h(tag, attrs, [slots.default?.(), slots.overlay?.(), slots.toolbar?.()])
  const component = evaluate(
    pageCode,
    {
      'vue-router': { useRoute: () => route, useRouter: () => ({ push() {} }) },
      'ant-design-vue': {
        message: {
          info: (text) => notices.push({ type: 'info', text }),
          warning: (text) => notices.push({ type: 'warning', text }),
          error: (text) => notices.push({ type: 'error', text }),
          success: (text) => notices.push({ type: 'success', text }),
        },
      },
      '@/stores/loginUser': { useLoginUserStore: () => user },
      '@/api/appController': {
        getAppVoById: async ({ id }) =>
          response({
            id,
            userId: '456',
            initPrompt: initialPrompt,
            ...server.app?.(id),
          }),
        listMyAppVoByPage: (data, options) => server.projects?.(data, options) ?? response({ records: [] }),
        deployApp: (data, options) => server.deploy(data, options),
      },
      '@/api/chatHistoryController': historyApi,
      '@/api/appTaskController': taskApi,
      '@/api/workspaceStatus': workspaceApi,
      '@/request': { default: request },
      '@/components/AppDetailModal.vue': { default: plainComponent },
      '@/components/ChatHistoryMessages.vue': { default: plainComponent },
      '@/components/ImageAttachmentStrip.vue': { default: plainComponent },
      '@/components/WorkspacePreview.vue': { default: passthrough('div') },
      '@/composables/useImageAttachments': evaluate(attachmentsCode, {
        '@/api/appTaskController': taskApi,
      }),
      '@/utils/processFold': evaluate(processCode, {}),
      '@/utils/processAudit': evaluate(auditCode, {}),
      '@/config/env': env,
      '@/utils/codeGenTypes': { CodeGenTypeEnum: { HTML: 'html' }, formatCodeGenType: (type) => type },
      '@/utils/visualEditor': evaluate(
        editorCode,
        {},
        { window: { location: { href: 'http://chat.test/' } } },
      ),
      '@ant-design/icons-vue': new Proxy({}, { get: () => plainComponent }),
    },
    {
      EventSource: FakeEventSource,
      ResizeObserver: class {
        observe() {}
        disconnect() {}
      },
      fetch: async (url, options) => {
        assert.match(url, /\/api\/static\//)
        assert.equal(options.credentials, 'omit')
        assert.ok(options.signal instanceof AbortSignal)
        previewRequests.push({ url, signal: options.signal })
        const exists = server.previewExists ? await server.previewExists(url, options) : true
        return new Response(null, {
          status: exists ? 200 : 404,
          headers: exists ? { 'content-type': 'text/html; charset=utf-8' } : {},
        })
      },
      window: {
        addEventListener: browser.addEventListener.bind(browser),
        removeEventListener: browser.removeEventListener.bind(browser),
        location: { origin: 'http://chat.test' },
        history: browserHistory,
      },
      setTimeout: (callback, delay) => {
        const id = Symbol()
        timers.set(id, { callback, delay })
        return id
      },
      clearTimeout: (id) => timers.delete(id),
    },
  ).default
  const view = server.renderAudit || server.renderWorkspace ? createAuditRenderer() : undefined
  if (server.renderWorkspace) {
    component.render = evaluate(workspaceTemplate, {
      vue: { ...Vue, vModelText: {}, vShow: {} },
    }).render
  } else if (server.renderAudit) {
    const { default: History } = loadAuditModule('components/ChatHistoryMessages.vue', {
      '@/api/chatHistoryController': historyApi,
    })
    component.render = (_ctx, _cache, _props, setup) => {
      return h(History, {
        messages: setup.messages,
        canViewDetails: setup.isOwner || setup.isAdmin,
        restricted: !setup.isOwner,
        appId: setup.appId,
        'onUpdate:processOpen': setup.setProcessOpen,
      })
    }
  } else {
    component.render = () => null
  }
  const renderer = view?.renderer ?? createRenderer({ createComment: () => ({}), insert() {}, remove() {} })
  const app = renderer.createApp(component)
  if (server.renderWorkspace) {
    for (const tag of ['RouterLink', 'a-dropdown', 'a-menu', 'a-menu-item', 'a-alert']) {
      app.component(tag, passthrough(tag))
    }
  }
  const state = app.mount(view?.root ?? {}).$.setupState
  let mounted = true
  const unmount = () => {
    if (mounted) app.unmount()
    mounted = false
  }
  t.after(unmount)
  return {
    route,
    user,
    browserHistory,
    browser,
    previewRequests,
    state,
    streams,
    requests,
    auditView: view,
    notices,
    unmount,
    restoreFromBrowserCache() {
      const event = new Event('pageshow')
      Object.defineProperty(event, 'persisted', { value: true })
      browser.dispatchEvent(event)
    },
    pendingTimers: () => [...timers.values()].map(({ delay }) => delay),
    runTimers(onlyDelay) {
      for (const [id, { callback, delay }] of [...timers]) {
        if (onlyDelay != null && onlyDelay !== delay) continue
        timers.delete(id)
        callback()
      }
    },
    text: () => state.messages.map((entry) => entry.content),
  }
}

test('两个首发交接并发进入，使用稳定请求 ID 并回放同一任务', async (t) => {
  const taskId = 'first'
  let submissions = 0
  let records = []
  const server = {
    routerState: { initialChat: { appId, attachments: [] } },
    active: () => null,
    history: () => records,
    submit: (data) => {
      assert.deepEqual(data, { appId, message: initialPrompt, clientRequestId: `init:${appId}` })
      return { taskId, conflict: false, reused: submissions++ === 1 }
    },
  }
  const a = mountChat(t, server)
  const b = mountChat(t, server)
  b.state.userInput = '用户正在输入的草稿'
  await flush()
  const startUrls = [
    '/app/workspace/status',
    '/app/chat/tasks/active',
    `/chatHistory/app/${appId}`,
    '/app/chat/tasks/active',
    '/app/chat/tasks',
  ]
  assert.deepEqual(
    a.requests.map(({ url }) => url),
    startUrls,
  )
  assert.deepEqual(
    b.requests.map(({ url }) => url),
    startUrls,
  )
  assert.equal(b.state.userInput, '用户正在输入的草稿')
  assert.deepEqual(a.text(), [initialPrompt, ''])
  assert.deepEqual(b.text(), [''])

  records = [row(31, 'user', initialPrompt)]
  for (const tab of [a, b]) {
    assert.equal(tab.streams[0].url.pathname, '/api/app/chat/tasks/first/events')
    tab.streams[0].emit('message', '30-0', { taskId, d: '预约' })
  }
  await flush()
  assert.deepEqual(a.text(), [initialPrompt, '预约'])
  assert.deepEqual(b.text(), a.text())

  records = [row(32, 'ai', '预约页面已交付'), ...records]
  for (const tab of [a, b]) {
    tab.streams[0].emit('done', '30-1', { taskId, status: 'success' })
  }
  await flush()
  for (const tab of [a, b]) {
    assert.deepEqual(tab.text(), [initialPrompt, '预约页面已交付'])
    assert.equal(tab.state.previewUrl, `${preview}?task=first`)
    assert.equal(tab.state.isChatBusy, false)
    assert.equal(tab.streams[0].readyState, 2)
  }
})

test('复查发现任务已提交时重新读历史，首发准入撞车时只刷新历史', async (t) => {
  let checks = 0
  let historyReads = 0
  const tab = mountChat(t, {
    active: () => (checks++ === 0 ? null : active('ended', 'succeeded')),
    history: () => (historyReads++ === 0 ? [] : oldHistory),
    submit: () => assert.fail('已有任务时不能自动提交'),
  })
  await flush()
  assert.equal(checks, 2)
  assert.equal(historyReads, 2)
  assert.deepEqual(tab.text(), ['创建网站', '旧预览已交付'])
  assert.equal(tab.streams.length, 0)
  assert.equal(tab.state.previewUrl, `${preview}?task=ended`)

  historyReads = 0
  const rejected = mountChat(t, {
    routerState: { initialChat: { appId, attachments: [] } },
    active: () => null,
    history: () => (historyReads++ === 0 ? [] : oldHistory),
    submit: () => ({ taskId: null, conflict: true, reused: false, code: 'HISTORY_EXISTS' }),
  })
  await flush()
  assert.equal(historyReads, 2)
  assert.deepEqual(rejected.text(), ['创建网站', '旧预览已交付'])
  assert.deepEqual(rejected.notices, [])
  assert.equal(rejected.streams.length, 0)
})

test('已有历史不会重发初始提示词，翻页原样发送同秒复合游标', async (t) => {
  const firstPage = Array.from({ length: 10 }, (_, index) =>
    row(1900000000000000010n - BigInt(index), 'ai', String(10 - index)),
  )
  const tab = mountChat(t, {
    active: () => null,
    history: (params) => (params.lastId ? [row(1900000000000000000n, 'user', '0')] : firstPage),
    submit: () => assert.fail('有旧历史时不能自动提交'),
  })
  await flush()
  assert.equal(tab.state.previewUrl, preview)
  assert.equal(tab.state.hasMoreHistory, true)
  tab.state.loadMoreHistory()
  await flush()
  assert.deepEqual(tab.requests.at(-1).params, {
    pageSize: 10,
    lastCreateTime: time,
    lastId: '1900000000000000001',
  })
  assert.deepEqual(
    tab.text(),
    Array.from({ length: 11 }, (_, index) => String(index)),
  )
  assert.equal(tab.state.hasMoreHistory, false)
})

test('首轮失败后续接任务与连续失败重入，均先确认有可访问的预览', async (t) => {
  const failedHistory = [
    row(4, 'ai', '再次失败'),
    row(3, 'user', '再试一次'),
    row(2, 'ai', '生成失败'),
    row(1, 'user', '创建网站'),
  ]
  const recovering = mountChat(t, {
    active: () => active('retry'),
    history: () => failedHistory.slice(2),
    previewExists: () => false,
  })
  const failed = mountChat(t, {
    active: () => active('retry', 'failed'),
    history: () => failedHistory,
    previewExists: () => false,
  })
  await flush()
  assert.equal(recovering.state.isGenerating, true)
  assert.equal(recovering.state.previewUrl, '')
  assert.equal(failed.state.previewUrl, '')
  assert.equal(failed.streams.length, 0)
})

test('切换应用忽略迟到部署结果，新请求用配置域名且失败时保留原发布', async (t) => {
  const nextApp = '1900000000000000060'
  const deployments = []
  const tab = mountChat(t, {
    active: () => null,
    history: () => oldHistory,
    app: (id) => ({ deployKey: id === nextApp ? 'existing' : undefined }),
    deploy: (data, options) =>
      new Promise((resolve) => deployments.push({ data, options, resolve })),
  })
  await flush()
  const old = tab.state.deployApp()
  assert.equal(tab.state.deploying, true)
  tab.route.params.id = nextApp
  await flush()
  assert.equal(deployments[0].options.signal.aborted, true)
  assert.equal(tab.state.deployUrl, 'https://publish.test/existing')

  const current = tab.state.deployApp()
  deployments[0].resolve(response('http://localhost/old'))
  await old
  assert.equal(tab.state.deploying, true)
  assert.equal(tab.state.showDeployNotice, false)
  assert.equal(tab.state.deployUrl, 'https://publish.test/existing')

  deployments[1].resolve(response('http://localhost/new'))
  await current
  assert.equal(tab.state.deployUrl, 'https://publish.test/new')
  assert.equal(tab.state.showDeployNotice, true)

  const failed = tab.state.deployApp()
  deployments[2].resolve({ data: { code: 40000, message: '部署失败' } })
  await failed
  assert.equal(tab.state.deploying, false)
  assert.equal(tab.state.showDeployNotice, false)
  assert.equal(tab.state.deployUrl, 'https://publish.test/new')
})

test('发布地址配置无效时提示并且不提交部署请求', async (t) => {
  let requests = 0
  const tab = mountChat(t, {
    active: () => null,
    history: () => oldHistory,
    deployBase: () => '',
    deploy: () => {
      requests += 1
      return response('http://localhost/new')
    },
  })
  await flush()
  await tab.state.deployApp()
  assert.equal(requests, 0)
  assert.equal(tab.state.deploying, false)
  assert.deepEqual(tab.notices, [{ type: 'error', text: '发布地址配置无效，请联系管理员' }])
})

test('预览侧栏在无产物时常驻，可独立收起且预览就绪不覆盖收起选择', async (t) => {
  let available = false
  const tab = mountChat(t, {
    renderWorkspace: true,
    active: () => null,
    history: () => oldHistory,
    previewExists: () => available,
  })
  const { byClass, findAll } = tab.auditView
  const toggle = () => findAll((node) => node.props['aria-controls'] === 'workspace-preview')[0]
  await flush()
  assert.equal(byClass('preview-section').length, 1)
  assert.match(treeText(byClass('preview-empty')[0]), /生成网页后会显示在这里/)
  assert.equal(findAll((node) => node.tag === 'iframe').length, 0)
  assert.equal(toggle().props['aria-expanded'], true)
  assert.equal(findAll((node) => node.props['aria-label'] === '新窗口打开')[0].props.disabled, true)

  toggle().props.onClick()
  await flush()
  assert.equal(byClass('preview-section').length, 0)
  assert.equal(toggle().props['aria-label'], '展开预览')
  available = true
  tab.state.refreshPreview()
  await flush()
  const refreshed = new URL(tab.state.previewUrl)
  assert.equal(refreshed.origin + refreshed.pathname, preview)
  assert.equal(refreshed.searchParams.has('refresh'), true)
  assert.equal(byClass('preview-section').length, 0)

  toggle().props.onClick()
  await flush()
  assert.equal(byClass('preview-section').length, 1)
  assert.equal(byClass('preview-empty').length, 0)
  assert.equal(findAll((node) => node.tag === 'iframe')[0].props.src, tab.state.previewUrl)
  assert.equal(findAll((node) => node.props['aria-label'] === '新窗口打开')[0].props.disabled, false)
})

test('未选择作品时也能展开和收起预览空状态', async (t) => {
  const tab = mountChat(t, {
    renderWorkspace: true,
    routeId: '',
    active: () => null,
    history: () => [],
  })
  await flush()
  const { byClass, findAll } = tab.auditView
  assert.equal(byClass('preview-section').length, 1)
  assert.match(treeText(byClass('preview-empty')[0]), /选择作品后查看预览/)
  assert.equal(findAll((node) => node.props['aria-label'] === '刷新预览')[0].props.disabled, true)
  tab.state.togglePreview()
  await flush()
  assert.equal(byClass('preview-section').length, 0)
})

test('对话隐藏内部版本状态，所有者部署仍以服务端状态为准', async (t) => {
  let current = workspaceStatus({
    hasUncommitted: true,
    stashCount: 2,
    deployable: false,
    reasonCode: 'WORKSPACE_DIRTY',
  })
  const tab = mountChat(t, {
    renderWorkspace: true,
    active: () => null,
    history: () => oldHistory,
    workspace: () => current,
    previewExists: () => false,
    deploy: () => response('http://localhost/first'),
  })
  const { root, byClass, findAll } = tab.auditView
  const assertInternalStatusHidden = () => {
    assert.equal(byClass('workspace-version').length, 0)
    assert.equal(findAll((node) => ['工作区状态', '刷新工作区状态'].includes(node.props['aria-label'])).length, 0)
    assert.doesNotMatch(treeText(root), /当前版本|abc1234|已有版本|未提交|收存|尚无提交|初始化|工作区状态/)
  }
  const deployButton = () => byClass('deploy-control')[0]
  const assertDeployHelp = async (hint) => {
    const help = findAll((node) => node.props['aria-label'] === '查看部署说明')[0]
    assert.ok(help, '首次部署与重新部署受限时均提供说明入口')
    assert.equal(help.tag, 'button', '使用可通过键盘和触屏操作的原生按钮')
    assert.notEqual(help.props.disabled, true)
    await help.props.onClick()
    await flush()
    assert.match(tab.notices.at(-1).text, hint)
    assert.doesNotMatch(tab.notices.at(-1).text, /Git|提交|收存|初始化|工作区/)
  }
  await flush()
  assertInternalStatusHidden()
  assert.equal(deployButton().props.disabled, true)
  assert.match(deployButton().props.title, /网页有改动待验证.*对话/)
  await assertDeployHelp(/网页有改动待验证.*对话/)
  assert.equal(findAll((node) => node.props['aria-label'] === '刷新预览').length, 1)

  current = workspaceStatus({ stashCount: 2 })
  tab.restoreFromBrowserCache()
  await flush()
  assertInternalStatusHidden()
  assert.equal(deployButton().props.disabled, false)
  assert.equal(findAll((node) => node.props['aria-label'] === '查看部署说明').length, 0)
  assert.equal(tab.state.previewUrl, '')
  await deployButton().props.onClick()
  await flush()
  assert.equal(tab.state.deployUrl, 'https://publish.test/first')

  for (const [repositoryState, reasonCode, hint] of [
    ['uninitialized', 'WORKSPACE_UNINITIALIZED', /对话.*验证当前网页/],
    ['ready', 'NO_COMMIT', /对话.*验证当前网页/],
    ['unknown', 'WORKSPACE_UNKNOWN', /刷新页面后再试/],
  ]) {
    current = workspaceStatus({
      repositoryState, headCommit: null, hasUncommitted: null, stashCount: null,
      deployable: false, reasonCode,
    })
    tab.restoreFromBrowserCache()
    await flush()
    assertInternalStatusHidden()
    assert.equal(tab.state.isChatBusy, false, '仍可在对话中请派蒙处理')
    const redeploy = byClass('deploy-menu-action').find((button) => treeText(button).trim() === '重新部署')
    assert.equal(redeploy.props.disabled, true)
    assert.match(redeploy.props.title, hint)
    await assertDeployHelp(hint)
    assert.doesNotMatch(redeploy.props.title, /Git|提交|收存|初始化|工作区/)
    assert.equal(findAll((node) => node.props.href === 'https://publish.test/first').length, 1)
  }
})

test('真实 HTTP 409 刷新部署状态并保留发布链接，提示只使用面向用户的文案', async (t) => {
  for (const [body, reasonCode, hint] of [
    [{ reasonCode: 'BUILD_UNVERIFIED' }, 'BUILD_UNVERIFIED', /验证当前网页/],
    [{ data: { reasonCode: 'MATERIAL_PENDING' } }, 'MATERIAL_PENDING', /图片素材.*对话/],
    [{ message: '请先提交 Git 工作区' }, null, /刷新页面后再试/],
  ]) {
    let current = workspaceStatus()
    const tab = mountChat(t, {
      active: () => null,
      history: () => oldHistory,
      app: () => ({ deployKey: 'old' }),
      workspace: () => current,
      deploy: () => {
        current = workspaceStatus({ deployable: false, reasonCode })
        throw new AxiosError('Request failed with status code 409', 'ERR_BAD_REQUEST', undefined, undefined, {
          status: 409, data: body,
        })
      },
    })
    await flush()
    assert.equal(tab.state.canDeploy, true)
    await tab.state.deployApp()
    await flush()
    assert.deepEqual(tab.notices.map(({ type }) => type), ['warning'])
    assert.match(tab.notices[0].text, hint)
    assert.doesNotMatch(tab.notices[0].text, /Git|提交|收存|初始化|工作区/)
    assert.match(tab.state.deploymentReason, hint)
    assert.equal(tab.state.deploying, false)
    assert.equal(tab.state.canDeploy, false)
    assert.equal(tab.state.deployUrl, 'https://publish.test/old')
    assert.equal(tab.state.showDeployNotice, false)
    assert.equal(tab.requests.filter(({ url }) => url === '/app/workspace/status').length, 2)
  }
})

test('超过旧轮询预算后仍等待写入权释放，查询未知时保护草稿并自动恢复', async (t) => {
  let current = workspaceStatus({ writerPending: true, deployable: false, reasonCode: 'WRITER_PENDING' })
  let resolvePoll
  let submissions = 0
  const tab = mountChat(t, {
    renderWorkspace: true,
    routerState: { initialChat: { appId } },
    active: () => null,
    history: () => [],
    workspace: () => current,
    submit: () => {
      submissions++
      return { taskId: 'after-release' }
    },
    deploy: () => assert.fail('正在停止时不能部署'),
  })
  await flush()
  assert.equal(tab.state.canStartInitial, true)
  assert.equal(submissions, 0)
  assert.equal(tab.state.isChatBusy, true)
  assert.equal(tab.state.canDeploy, false)
  assert.match(tab.state.deploymentReason, /正在停止/)
  const { root, findAll } = tab.auditView
  const sendButton = () => findAll((node) => node.props['aria-label'] === '发送消息')[0]
  const stoppingNotice = () =>
    findAll((node) => node.props.role === 'status' && treeText(node).includes('正在停止生成'))
  assert.equal(stoppingNotice().length, 1)
  assert.equal(sendButton().props.disabled, true)
  tab.state.userInput = '保留草稿'
  await tab.state.sendMessage()
  await tab.state.startInitial()
  await tab.state.deployApp()
  assert.equal(tab.state.userInput, '保留草稿')
  assert.equal(submissions, 0)

  const statusReads = () => tab.requests.filter(({ url }) => url === '/app/workspace/status')
  current = new Promise((resolve) => { resolvePoll = resolve })
  tab.runTimers(2000)
  tab.runTimers(2000)
  assert.equal(statusReads().length, 2)
  assert.deepEqual(tab.pendingTimers(), [])
  current = workspaceStatus({ repositoryState: 'unknown', deployable: false })
  resolvePoll(current)
  await flush()
  assert.equal(tab.state.workspaceStatus.repositoryState, 'unknown')
  assert.equal(tab.state.isChatBusy, true, '未知状态不解除已经观测到的写入门槛')
  for (let attempt = 1; attempt < 14; attempt++) {
    tab.runTimers(tab.pendingTimers()[0])
    await flush()
  }
  assert.equal(statusReads().length, 15)
  assert.ok(statusReads().every(({ timeout }) => timeout === 5000))
  assert.deepEqual(tab.pendingTimers(), [30000])
  assert.equal(tab.state.canDeploy, false)
  assert.equal(stoppingNotice().length, 1)

  current = workspaceStatus()
  tab.runTimers(30000)
  await flush()
  assert.equal(tab.state.isChatBusy, false)
  assert.equal(tab.state.canDeploy, true)
  assert.deepEqual(tab.pendingTimers(), [])
  assert.equal(stoppingNotice().length, 0)
  assert.doesNotMatch(treeText(root), /正在停止生成/)
  assert.equal(sendButton().props.disabled, false)
  await tab.state.sendMessage()
  assert.equal(submissions, 1)
})

test('切换应用和卸载终止写入权轮询，旧应用的迟到结果不会覆盖新状态', async (t) => {
  const nextApp = '1900000000000000062'
  let resolveOld
  let firstRead = true
  const pending = workspaceStatus({ writerPending: true, deployable: false })
  const tab = mountChat(t, {
    active: () => null,
    history: () => oldHistory,
    workspace: ({ params }) => {
      if (params.appId === nextApp || firstRead) {
        firstRead = false
        return pending
      }
      return new Promise((resolve) => { resolveOld = resolve })
    },
  })
  await flush()
  tab.runTimers(2000)
  const oldRead = tab.requests.at(-1)
  tab.route.params.id = nextApp
  await flush()
  assert.equal(oldRead.signal.aborted, true)
  const newRead = tab.requests.find(
    ({ url, params }) => url === '/app/workspace/status' && params?.appId === nextApp,
  )
  assert.equal(newRead.signal.aborted, false)
  resolveOld(workspaceStatus())
  await flush()
  assert.equal(tab.state.writerPending, true)
  assert.equal(tab.state.canDeploy, false)
  assert.deepEqual(tab.pendingTimers(), [2000])
  tab.unmount()
  assert.equal(newRead.signal.aborted, true)
  assert.deepEqual(tab.pendingTimers(), [])
})

test('取消重放只收尾一次，作废已在途的状态快照并轮询直到释放', async (t) => {
  const taskId = 'task-with-stable-terminal'
  let records = oldHistory
  let resolveStale
  let current = new Promise((resolve) => { resolveStale = resolve })
  const tab = mountChat(t, {
    active: () => active(taskId),
    history: () => records,
    workspace: () => current,
  })
  await flush()
  const stream = tab.streams[0]
  const historyReads = () => tab.requests.filter(({ url }) => url.startsWith('/chatHistory/app/')).length
  const priorHistory = historyReads()
  const priorProbes = tab.previewRequests.length
  records = [{ ...row(3, 'ai', '已停止生成'), taskId }, ...records]
  current = workspaceStatus({ writerPending: true, deployable: false, reasonCode: 'WRITER_PENDING' })
  const payload = { taskId, eventId: 'durable-terminal', status: 'cancelled' }
  stream.emit('cancelled', '10-1', payload)
  stream.emit('cancelled', '999-1', payload)
  assert.equal(tab.state.writerPending, true)
  assert.equal(tab.requests.filter(({ url }) => url === '/app/workspace/status').length, 1)
  resolveStale(workspaceStatus())
  await flush()
  assert.equal(tab.state.writerPending, true)
  assert.equal(tab.state.canDeploy, false)
  assert.equal(historyReads(), priorHistory + 1)
  assert.equal(tab.previewRequests.length, priorProbes + 1)
  assert.equal(tab.text().filter((text) => text === '已停止生成').length, 1)
  current = workspaceStatus()
  tab.runTimers(2000)
  await flush()
  assert.equal(tab.state.writerPending, false)
  assert.equal(tab.state.isChatBusy, false)
  assert.equal(tab.state.canDeploy, true)
  assert.deepEqual(tab.pendingTimers(), [])
})

test('Vue 缺少预览产物时仍可刷新，浏览器恢复和已有预览刷新都重新探测', async (t) => {
  let hasArtifact = false
  let current = workspaceStatus({
    hasActiveTask: true, writerPending: true, deployable: false, reasonCode: 'TASK_ACTIVE',
  })
  const tab = mountChat(t, {
    active: () => active('vue-run'),
    history: () => oldHistory,
    app: () => ({ codeGenType: 'vue_project', deployKey: 'old-vue' }),
    workspace: () => current,
    previewExists: (url) => {
      assert.match(url, /vue_project_\d+\/dist\/index\.html/)
      return hasArtifact
    },
  })
  await flush()
  assert.equal(tab.state.isGenerating, true)
  assert.equal(tab.state.writerStopping, false)
  assert.match(tab.state.deploymentReason, /生成结束后可部署/)
  assert.equal(tab.state.previewUrl, '')
  assert.equal(tab.state.deployUrl, 'https://publish.test/old-vue')
  hasArtifact = true
  tab.state.refreshPreview()
  await flush()
  const firstPreview = tab.state.previewUrl
  assert.match(firstPreview, /dist\/index\.html\?refresh=/)
  tab.state.refreshPreview()
  await flush()
  assert.notEqual(tab.state.previewUrl, firstPreview)
  assert.equal(tab.previewRequests.length, 3)

  hasArtifact = false
  tab.restoreFromBrowserCache()
  await flush()
  assert.equal(tab.state.previewUrl, '')
  assert.equal(tab.state.deployUrl, 'https://publish.test/old-vue')
  assert.equal(tab.previewRequests.length, 4)
  assert.equal(tab.requests.filter(({ url }) => url === '/app/workspace/status').length, 2)

  current = { ...current, reasonCode: 'WRITER_PENDING' }
  tab.restoreFromBrowserCache()
  await flush()
  assert.equal(tab.state.isGenerating, true)
  assert.equal(tab.state.writerStopping, true)
  assert.match(tab.state.deploymentReason, /正在停止/)
  assert.deepEqual(tab.pendingTimers(), [2000])
})

test('发送撞上后端写入门槛时保留草稿，自动确认释放后可再次发送', async (t) => {
  let current = workspaceStatus()
  const submissions = []
  const tab = mountChat(t, {
    active: () => null,
    history: () => oldHistory,
    workspace: () => current,
    submit: (body) => {
      submissions.push(body)
      if (submissions.length > 1) return { taskId: 'followup' }
      current = workspaceStatus({ writerPending: true, deployable: false, reasonCode: 'WRITER_PENDING' })
      return { taskId: null, conflict: true, reused: false, code: 'WRITER_PENDING' }
    },
  })
  await flush()
  tab.state.userInput = '请继续修改'
  await tab.state.sendMessage()
  await flush()
  assert.equal(tab.state.userInput, '请继续修改')
  assert.equal(tab.state.confirmationRequired, false)
  assert.equal(tab.state.isChatBusy, true)
  await tab.state.sendMessage()
  assert.equal(submissions.length, 1)
  current = workspaceStatus()
  tab.runTimers(2000)
  await flush()
  await tab.state.sendMessage()
  assert.deepEqual(submissions, [submissions[0], submissions[0]])
  assert.equal(tab.state.userInput, '')
  assert.equal(tab.streams.length, 1)
})

test('并发撞车原样保留输入，重连事件去重，失败时保留旧预览和失败原因', async (t) => {
  const taskId = 'working'
  let task = null
  let records = oldHistory
  const server = {
    active: () => task,
    history: () => records,
    submit: (data) => {
      assert.match(data.clientRequestId, /^[0-9a-f-]{36}$/)
      if (task) return { taskId, conflict: true, reused: false }
      task = active(taskId)
      records = [row(3, 'user', data.message), ...records]
      return { taskId, conflict: false, reused: false }
    },
  }
  const a = mountChat(t, server)
  const b = mountChat(t, server)
  await flush()
  a.state.userInput = '修改标题'
  await a.state.sendMessage()
  b.state.userInput = '  自己的下一条草稿  '
  await b.state.sendMessage()
  assert.equal(a.state.userInput, '')
  assert.equal(b.state.userInput, '  自己的下一条草稿  ')
  assert.deepEqual(b.notices, [{ type: 'info', text: '该应用正在生成' }])
  const c = mountChat(t, server)
  await flush()
  for (const tab of [a, b, c]) {
    const source = tab.streams[0]
    source.emit('message', '31-8', { taskId, d: '构建' })
    source.disconnect(0)
    source.emit('message', '31-8', { taskId, d: '构建' })
    source.emit('message', '31-7', { taskId, d: '旧片段' })
    source.emit('message', '31-10', { taskId, d: '一次' })
    source.emit('status', '31-11', { taskId, phase: 'repairing', attempt: 2 })
    source.emit('status', '31-11', { taskId, phase: 'repairing', attempt: 2 })
  }
  await flush()
  for (const tab of [a, b, c]) {
    assert.deepEqual(tab.text(), ['创建网站', '旧预览已交付', '修改标题', '构建一次'])
    assert.equal(tab.state.messages.at(-1).process.liveTitle, '正在修复并重新构建（第 2 次）')
    assert.deepEqual(
      tab.state.messages.at(-1).process.entries.map(({ id }) => id),
      ['31-11'],
    )
    assert.equal(tab.state.previewUrl, preview)
  }

  records = [{ ...row(4, 'ai', '未生成新版本'), taskId }, ...records]
  for (const tab of [a, b, c]) {
    const source = tab.streams[0]
    source.emit('business-error', '31-12', {
      taskId,
      status: 'failed',
      message: '构建修复次数已用尽',
    })
    source.emit('done', '31-13', { taskId, status: 'success' })
  }
  await flush()
  for (const tab of [a, b, c]) {
    assert.equal(tab.state.messages.at(-1).error, '构建修复次数已用尽')
    assert.equal(tab.state.previewUrl, preview)
    assert.equal(tab.state.isChatBusy, false)
    assert.equal(tab.streams[0].readyState, 2)
  }
  assert.equal(b.state.userInput, '  自己的下一条草稿  ')
})

test('手工重连发送最后的 SSE ID，过期提示回源且不保留残缺气泡', async (t) => {
  const taskId = 'recover'
  let task = active(taskId)
  let records = [row(3, 'user', '更新网站'), ...oldHistory]
  const tab = mountChat(t, { active: () => task, history: () => records })
  await flush()
  tab.streams[0].emit('message', '9007199254740993999-2', { taskId, d: '回放的前半段' })
  await flush()
  tab.streams[0].disconnect(2)
  tab.runTimers()
  await flush()
  const resumed = tab.streams[1]
  assert.equal(resumed.url.searchParams.get('lastEventId'), '9007199254740993999-2')
  resumed.emit('message', '9007199254740993999-2', { taskId, d: '重复的前半段' })
  assert.equal(tab.text().at(-1), '回放的前半段')

  records = [row(4, 'ai', '已保存的全文'), ...records]
  task = active(taskId, 'succeeded')
  resumed.emit('status', '0-0', { taskId, phase: 'resync_required' })
  await flush()
  assert.equal(resumed.readyState, 2)
  assert.equal(tab.streams.length, 2)
  assert.deepEqual(tab.text(), ['创建网站', '旧预览已交付', '更新网站', '已保存的全文'])
  assert.equal(tab.state.previewUrl, `${preview}?task=recover`)
})

test('切换应用和卸载页面会关闭旧流并忽略迟到的事件', async (t) => {
  const otherId = '1900000000000000061'
  const tab = mountChat(t, {
    active: (id) => active(id === appId ? 'original' : 'other'),
    history: (_, id) => [row(3, 'user', id)],
  })
  await flush()
  const original = tab.streams[0]
  const originalSignal = tab.requests[0].signal
  tab.route.params.id = otherId
  await flush()
  assert.equal(original.readyState, 2)
  assert.equal(originalSignal.aborted, true)
  assert.match(tab.streams[1].url.pathname, /\/other\/events$/)
  original.emit('message', '40-0', { taskId: 'original', d: '过时事件' })
  assert.deepEqual(tab.text(), [otherId, ''])
  tab.unmount()
  assert.equal(tab.streams[1].readyState, 2)
})

test('回切确认沿用已受理的请求并保留新草稿，旁路作品继续独立', async (t) => {
  const otherId = '1900000000000000061'
  const taskId = 'accepted-once'
  const requests = []
  let resolveFirst
  let task
  let records = oldHistory
  let created = 0
  const tab = mountChat(t, {
    active: (id) => id === appId ? task : null,
    history: (_, id) => id === appId ? records : [row(8, 'user', 'B 的历史')],
    submit: (data) => {
      requests.push(data)
      if (requests.length === 1) {
        created++
        task = active(taskId)
        return new Promise((resolve) => { resolveFirst = resolve })
      }
      if (data.clientRequestId !== requests[0].clientRequestId) {
        created++
        assert.fail('应复用已受理的原始请求')
      }
      return { taskId, status: 'succeeded', reused: true, conflict: false }
    },
  })
  await flush()
  tab.state.userInput = 'A 的待发送内容'
  const first = tab.state.sendMessage()
  tab.state.userInput = 'A 稍后写的新草稿'
  tab.route.params.id = otherId
  await flush()
  tab.state.userInput = 'B 的草稿'
  task = active(taskId, 'succeeded')
  records = [{ ...row(4, 'ai', 'A 已生成'), taskId }, row(3, 'user', requests[0].message), ...records]
  resolveFirst({ taskId, status: 'running', reused: false, conflict: false })
  await first
  assert.deepEqual(tab.text(), ['B 的历史'])
  assert.equal(tab.state.userInput, 'B 的草稿')
  assert.equal(tab.streams.length, 0)

  tab.route.params.id = appId
  await flush()
  assert.equal(tab.state.confirmationRequired, true)
  await tab.state.sendMessage()
  assert.equal(requests.length, 1)
  await tab.state.retryPending()
  assert.deepEqual(requests[1], requests[0])
  assert.equal(created, 1)
  assert.equal(tab.state.confirmationRequired, false)
  assert.equal(tab.state.userInput, 'A 稍后写的新草稿')
  assert.equal(tab.text().at(-1), 'A 已生成')
  assert.equal(tab.streams.length, 0)

  tab.route.params.id = otherId
  await flush()
  assert.equal(tab.state.userInput, 'B 的草稿')
})

test('作品切换终止未完成上传，已上传项重新加载缩略图并保留原顺序', async (t) => {
  const otherId = '1900000000000000061'
  const image = attachment('1900000000000000081')
  let delayedSignal
  let finishUpload
  const tab = mountChat(t, {
    active: () => null,
    history: () => [],
    previewExists: () => false,
    submit: () => assert.fail('浏览未首发作品时不提交生成'),
    upload: (file, config) => {
      if (file.name === 'ready.png') return response(image)
      delayedSignal = config.signal
      return new Promise((resolve) => { finishUpload = resolve })
    },
  })
  await flush()
  tab.state.addFiles([imageFile('ready.png'), imageFile('unfinished.png')])
  await flush()
  const oldUrl = tab.state.images[0].previewUrl
  tab.route.params.id = otherId
  await flush()
  assert.equal(delayedSignal.aborted, true)
  assert.deepEqual(tab.state.images, [])
  finishUpload(response(attachment('1900000000000000082')))
  await flush()
  tab.route.params.id = appId
  await flush()
  assert.deepEqual(tab.state.readyImageIds, [image.id])
  assert.notEqual(tab.state.images[0].previewUrl, oldUrl)
  assert.equal(tab.state.imagesUploading, false)
  assert.equal(tab.state.canStartInitial, true)
})

test('访客跳过私有请求，普通用户不能读取他人作品；管理员只加载获授权的历史', async (t) => {
  const denied = mountChat(t, {
    user: {},
    app: () => assert.fail('访客无须请求应用详情'),
    projects: () => assert.fail('访客无须请求作品列表'),
    history: () => assert.fail('访客无须请求历史'),
    active: () => assert.fail('访客无须请求任务'),
  })
  const other = mountChat(t, {
    user: { id: '789', userRole: 'user' },
    history: () => assert.fail('普通用户不能请求他人历史'),
    active: () => assert.fail('不能请求他人的活动任务'),
  })
  const admin = mountChat(t, {
    user: { id: '789', userRole: 'admin' },
    history: () => [{ ...row(3, 'user', '别人的附件'), attachments: [attachment('1900000000000000081')] }],
    active: () => assert.fail('只读对话不能请求活动任务'),
  })
  await flush()
  assert.equal(denied.state.accountId, '')
  assert.deepEqual(denied.requests, [])
  assert.match(other.state.workspaceError, /没有权限/)
  assert.equal(other.state.isOwner, false)
  assert.deepEqual(other.requests, [])
  assert.equal(admin.state.isOwner, false)
  assert.equal(admin.state.messages[0].allowImageRequests, false)
  assert.equal(admin.state.previewUrl, preview)
  assert.deepEqual(admin.requests.map(({ url }) => url), [
    '/app/workspace/status',
    '/chatHistory/app/' + appId,
  ])
  assert.equal(admin.state.workspaceStatus.headCommit.shortHash, 'abc1234')
  assert.equal(admin.state.canDeploy, false)
})

test('跨源预览须确认编辑已开启，退出或导航后忽略迟到的点选消息', () => {
  const selected = []
  const states = []
  const sent = []
  const origin = new URL(preview).origin
  const contentWindow = {
    postMessage: (data, targetOrigin) => sent.push({ ...data, targetOrigin }),
  }
  const iframe = {
    src: preview + '?task=delivered',
    contentWindow,
    get contentDocument() {
      return null
    },
  }
  const { VisualEditor } = evaluate(
    editorCode,
    {},
    {
      window: { location: { href: 'http://chat.test/app/chat/' + appId } },
    },
  )
  const editor = new VisualEditor({
    onElementSelected: (element) => selected.push(element),
    onEditStateChange: (state) => states.push(state),
  })
  const receive = (type, data = {}, overrides = {}) =>
    editor.handleIframeMessage({
      source: contentWindow,
      origin,
      data: { channel: 'paimeng-visual-editor', connectionId: sent[0].connectionId, type, ...data },
      ...overrides,
    })
  const element = {
    tagName: 'path',
    id: '',
    className: 'icon',
    textContent: '',
    selector: 'svg > path.icon',
  }

  editor.onIframeLoad(iframe)
  assert.equal(sent[0].type, 'connect')
  assert.equal(sent[0].targetOrigin, origin)
  assert.equal(editor.toggleEditMode(), false)
  receive('ready', { pageUrl: iframe.src }, { source: {} })
  receive('ready', { pageUrl: iframe.src }, { origin: 'http://unrelated.test' })
  receive('ready', { pageUrl: 'http://test/api/other/' })
  assert.equal(editor.toggleEditMode(), false)
  receive('ready', { pageUrl: iframe.src })
  assert.equal(editor.toggleEditMode(), true)
  const first = sent.at(-1).editId
  assert.deepEqual(states, ['starting'])
  editor.disableEditMode()
  receive('editing', { editId: first, pageUrl: iframe.src })
  assert.deepEqual(states, ['starting', 'idle'])

  assert.equal(editor.toggleEditMode(), true)
  const editId = sent.at(-1).editId
  assert.notEqual(editId, first)
  receive('editing', { editId, pageUrl: iframe.src })
  assert.equal(states.at(-1), 'editing')
  receive('selected', { editId, element, pageUrl: 'http://test/api/other/' })
  receive('selected', { editId, element: { ...element, selector: [] }, pageUrl: iframe.src })
  assert.deepEqual(selected, [])
  receive('selected', {
    editId,
    element,
    pageUrl: iframe.src + '&filter=open%20now&task=business#/items?task=15',
  })
  receive('selected', { editId, element, pageUrl: preview + 'about.html?task=business#team' })
  assert.deepEqual(
    selected.map(({ pagePath, selector }) => [pagePath, selector]),
    [
      ['?filter=open%20now&task=business#/items?task=15', 'svg > path.icon'],
      ['about.html?task=business#team', 'svg > path.icon'],
    ],
  )

  editor.onIframeLoad(iframe)
  receive('selected', { editId, element, pageUrl: iframe.src })
  assert.equal(selected.length, 2)
  assert.equal(states.at(-1), 'idle')
  editor.disconnect()
})

test('预览脚本点选 SVG 后，聊天提交选择器并在任务交付后更新预览', async (t) => {
  const taskId = 'svg-update'
  let records = oldHistory
  const tab = mountChat(t, {
    active: () => null,
    history: () => records,
    submit: ({ message }) => {
      assert.equal(
        message,
        '换成蓝色\n\n选中元素信息：\n- 页面路径: #/icons?size=large\n- 标签: path' +
          '\n- 选择器: svg#badge > path.glyph:nth-child(1)',
      )
      records = [row(3, 'user', message), ...records]
      return { taskId, conflict: false, reused: false }
    },
  })
  await flush()

  const pageUrl = new URL(tab.state.previewUrl)
  pageUrl.hash = '/icons?size=large'
  const chatOrigin = 'http://chat.test'
  const listeners = new Map()
  const toFrame = []
  const contentWindow = {
    postMessage(data, origin) {
      assert.equal(origin, pageUrl.origin)
      toFrame.push(data)
    },
  }
  const parent = {
    postMessage(data, origin) {
      assert.equal(origin, chatOrigin)
      tab.state.onPreviewMessage({ source: contentWindow, origin: pageUrl.origin, data })
    },
  }
  const browser = {
    parent,
    location: pageUrl,
    history: {
      pushState(_state, _unused, url) {
        pageUrl.href = new URL(url, pageUrl).href
      },
      replaceState(_state, _unused, url) {
        pageUrl.href = new URL(url, pageUrl).href
      },
    },
    addEventListener: (type, listener) => listeners.set(type, listener),
    removeEventListener: (type) => listeners.delete(type),
  }
  const deliver = () => {
    for (const data of toFrame.splice(0)) {
      listeners.get('message')({ source: parent, origin: chatOrigin, data })
    }
  }

  class FakeElement {
    id = ''
    classList = []
    attributes = new Map()
    children = []
    style = {}
    constructor(localName) {
      this.tagName = localName
      this.localName = localName
    }
    appendChild(child) {
      this.children.push(child)
      child.parentElement = this
    }
    setAttribute(name, value) {
      this.attributes.set(name, value)
    }
    removeAttribute(name) {
      this.attributes.delete(name)
    }
    remove() {}
  }
  const doc = {
    head: new FakeElement('head'),
    body: new FakeElement('body'),
    createElement: (name) => new FakeElement(name),
  }
  const svg = new FakeElement('svg')
  svg.id = 'badge'
  doc.body.appendChild(svg)
  const path = new FakeElement('path')
  path.classList = ['glyph']
  path.className = { baseVal: 'glyph' }
  svg.appendChild(path)
  const bridge = readFileSync(
    new URL('../../paimeng-backend/src/main/resources/preview/visual-editor.js', import.meta.url),
    'utf8',
  )
  const runBridge = new Function(
    'window',
    'document',
    'Element',
    'CSS',
    'setTimeout',
    'clearTimeout',
    bridge,
  )
  runBridge(
    browser,
    doc,
    FakeElement,
    { escape: (name) => name },
    () => 1,
    () => {},
  )

  const iframe = { src: tab.state.previewUrl, contentWindow }
  tab.state.previewFrame = iframe
  tab.state.onIframeLoad({ currentTarget: iframe })
  deliver()
  assert.equal(listeners.has('click'), false)
  tab.state.toggleEditMode()
  assert.equal(tab.state.isEditMode, false)
  deliver()
  assert.equal(tab.state.isEditMode, true)

  const selectPath = () => {
    let prevented = false
    listeners.get('click')({
      target: path,
      preventDefault: () => {
        prevented = true
      },
      stopImmediatePropagation() {},
    })
    assert.equal(prevented, true)
    assert.equal(tab.state.selectedElementInfo.className, 'glyph')
    assert.equal(path.attributes.has('data-paimeng-visual-selected'), true)
  }
  selectPath()
  browser.history.pushState({}, '', '#/other')
  assert.equal(tab.state.selectedElementInfo, null)
  assert.equal(path.attributes.has('data-paimeng-visual-selected'), false)
  selectPath()
  assert.equal(tab.state.selectedElementInfo.pagePath, '#/other')
  browser.history.replaceState({}, '', '#/icons?size=large')
  assert.equal(tab.state.selectedElementInfo, null)
  assert.equal(path.attributes.has('data-paimeng-visual-selected'), false)
  selectPath()

  tab.state.toggleEditMode()
  deliver()
  assert.equal(listeners.has('click'), false)
  assert.equal(path.attributes.has('data-paimeng-visual-selected'), false)
  assert.equal(tab.state.selectedElementInfo, null)

  tab.state.toggleEditMode()
  deliver()
  selectPath()
  tab.state.userInput = '换成蓝色'
  await tab.state.sendMessage()
  deliver()
  assert.equal(tab.state.isEditMode, false)
  assert.equal(listeners.has('click'), false)

  records = [row(4, 'ai', '已更新 SVG'), ...records]
  tab.streams[0].emit('done', '50-1', { taskId, status: 'success' })
  await flush()
  assert.equal(tab.state.previewUrl, preview + '?task=' + taskId)
})

const attachment = (id) => ({
  id: String(id),
  url: '/api/app/chat/images/' + id + '/content',
  mimeType: 'image/png',
  sizeBytes: 9,
  width: 10,
  height: 10,
})
const imageFile = (name = '参考图.png') => new File(['png bytes'], name, { type: 'image/png' })
const stoppedProcess = {
  version: 1,
  startedAt: '2026-11-29T02:00:00Z',
  finishedAt: '2026-11-29T02:00:11Z',
  durationMs: 11_000,
  outcome: 'cancelled',
  items: [{ id: 'reply-saved', kind: 'reply', text: '历史中保存的过程' }],
}
const businessError = (message, data) => ({ data: { code: 40000, message, data } })

const auditTool = (toolName, argumentsText, output = null) => ({
  kind: 'tool', toolName, arguments: argumentsText, output, outputFormat: 'text',
})
const auditResponse = (messageId, stepId, detail) =>
  response({ messageId, stepId, status: 'completed', kind: detail.kind, detail })
const auditRequests = (tab) => tab.requests.filter(({ url }) => url.includes('/process-steps/'))

for (const matchById of [true, false]) {
  test(`详情与分组按成员迁移到历史消息（${matchById ? '任务 ID' : '过程记录比对'}）`, async (t) => {
    const taskId = 'audit-regroup'
    let records = [row(3, 'user', '本轮请求'), ...oldHistory]
    const tab = mountChat(t, {
      renderAudit: true,
      active: () => active(taskId),
      history: () => records,
      detail: (messageId, stepId) => auditResponse(messageId, stepId, auditTool('readFile', '{}', '历史详情-' + stepId)),
    })
    await flush()
    const [memory, read2, read3] = ['agent-memory-1', 'read2', 'read3']
    const items = ['read1', memory, read2, read3].map((id) =>
      id === memory
        ? { id, kind: 'tool', toolName: 'agentMemory', label: '应用长期记忆', status: 'completed' }
        : { id, kind: 'tool', toolName: 'readFile', status: 'completed', hasDetail: true },
    )
    const stream = tab.streams[0]
    for (const [index, item] of items.entries()) {
      stream.emit('status', '500-' + index, {
        taskId, phase: 'tool_completed', itemId: item.id, ...item,
        detail: item.hasDetail ? auditTool('readFile', '{}', '实时详情-' + item.id) : undefined,
      })
    }
    await flush()
    const view = tab.auditView
    view.byClass('group-toggle')[0].props.onClick()
    await flush()
    view.byClass('step-toggle')[1].props.onClick()
    await flush()
    assert.deepEqual([...tab.state.messages.at(-1).expandedGroupIds], [read2, read3])
    assert.match(treeText(view.byClass('process-step-detail')[0]), /实时详情-read2/)
    assert.equal(auditRequests(tab).length, 0)

    tab.state.messagesContainer = { scrollTop: 37, scrollHeight: 300 }
    stream.emit('message', '500-4', { taskId, d: '最终摘要开始' })
    assert.equal(tab.state.messages.at(-1).processOpen, true)
    assert.equal(tab.state.messages.at(-1).manualProcessOpen, true)
    const [first, memoryItem, second, third] = items
    const terminal = {
      ...stoppedProcess, outcome: 'success', items: [first, second, third, memoryItem],
    }
    const history = { ...terminal, items: [first, second, third, { ...memoryItem, hasDetail: false }] }
    records = [
      { ...row(4, 'ai', '最终摘要'), taskId: matchById ? taskId : undefined, processRecord: history },
      ...records,
    ]
    stream.emit('done', '500-5', { taskId, status: 'success', processRecord: terminal })
    await flush()

    const saved = tab.state.messages.at(-1)
    assert.equal(saved.key, 'history:4')
    assert.equal(saved.processOpen, true)
    assert.equal(tab.state.messagesContainer.scrollTop, 37)
    assert.equal(saved.process.entries[0].id, 'read1')
    assert.equal(view.byClass('group-toggle')[0].props['aria-expanded'], true)
    assert.equal(view.byClass('step-toggle')[1].props['aria-expanded'], true)
    assert.match(treeText(view.byClass('process-step-detail')[0]), /历史详情-read2/)
    assert.equal(saved.stepDetails.get(read3).detail.output, '实时详情-read3')
    assert.deepEqual(auditRequests(tab).map(({ url }) => url.split('/').at(-1)), [read2])
    view.byClass('step-toggle')[2].props.onClick()
    await flush()
    assert.match(treeText(view.byClass('process-step-detail')[1]), /历史详情-read3/)
    assert.deepEqual(auditRequests(tab).map(({ url }) => url.split('/').at(-1)), [read2, read3])
  })
}

test('轻量终态首次展开只用最新缓存，历史同步仅补拉已开步骤，拒绝时清除缓存', async (t) => {
  const taskId = 'audit-deferred'
  let records = oldHistory
  let resolveHistory
  const pendingDetail = new Map()
  const tab = mountChat(t, {
    renderAudit: true,
    active: () => active(taskId),
    history: () => records,
    detail: (messageId, stepId, config) => {
      assert.equal(messageId, '4')
      assert.equal(config.method, 'GET')
      return new Promise((resolve) => pendingDetail.set(stepId, resolve))
    },
  })
  await flush()
  const stream = tab.streams[0]
  const events = [
    ['tool_completed', 'cached', 'readFile', { detail: auditTool('readFile', '{}', '最新实时输出') }],
    ['tool_completed', 'missing', 'writeFile', { detailDeferred: true }],
    ['tool_running', 'web:deferred', 'searchWeb', { detail: auditTool('searchWeb', '{"query":"开始时的参数"}') }],
    ['tool_completed', 'web:deferred', 'searchWeb', { detailDeferred: true }],
    ['tool_completed', 'closed', 'publishImage', { detailDeferred: true }],
  ]
  for (const [index, [phase, itemId, toolName, fields]] of events.entries()) {
    stream.emit('status', '501-' + index, { taskId, phase, itemId, toolName, hasDetail: true, ...fields })
    if (phase === 'tool_running') {
      await flush()
      assert.match(tab.state.messages.at(-1).stepDetails.get(itemId).detail.arguments, /开始时的参数/)
    }
  }
  await flush()
  const items = events.filter(([phase]) => phase === 'tool_completed').map(([, id, toolName]) => ({
    id, kind: 'tool', toolName, status: 'completed', hasDetail: true,
  }))
  const terminal = { ...stoppedProcess, items, outcome: 'success' }
  records = new Promise((resolve) => { resolveHistory = resolve })
  stream.emit('done', '501-5', { taskId, status: 'success', processRecord: terminal })
  await flush()
  assert.equal(tab.state.messages.at(-1).processOpen, false)
  const view = tab.auditView
  view.byClass('process-toggle')[0].props.onClick()
  await flush()
  for (const toggle of view.byClass('step-toggle').slice(0, 3)) toggle.props.onClick()
  await flush()
  const panels = () => view.byClass('process-step-detail')
  const copyButtons = (panel) => view.findAll((node) => node.props['aria-label']?.startsWith('复制'), panel)
  assert.match(treeText(panels()[0]), /最新实时输出/)
  for (const panel of panels().slice(1)) {
    assert.match(treeText(panel), /详情待同步/)
    assert.doesNotMatch(treeText(panel), /开始时的参数/)
    assert.ok(copyButtons(panel).every(({ props }) => props.disabled))
  }
  assert.equal(auditRequests(tab).length, 0)
  resolveHistory([{ ...row(4, 'ai', '结果已同步'), taskId, processRecord: terminal }, ...oldHistory])
  await flush()
  assert.deepEqual([...pendingDetail.keys()], ['cached', 'missing', 'web:deferred'])
  assert.equal(auditRequests(tab).length, 3)
  assert.match(auditRequests(tab)[2].url, /web%3Adeferred$/)
  view.byClass('step-toggle')[0].props.onClick()
  await flush()
  view.byClass('step-toggle')[0].props.onClick()
  await flush()
  assert.equal(auditRequests(tab).length, 3)

  pendingDetail.get('cached')({ data: { code: 40101 } })
  pendingDetail.get('missing')(auditResponse('4', 'missing', auditTool('writeFile', '{}', '补拉写入结果')))
  pendingDetail.get('web:deferred')(businessError('暂时失败'))
  await flush()
  assert.match(treeText(panels()[0]), /无权查看详情/)
  assert.doesNotMatch(treeText(panels()[0]), /最新实时输出/)
  assert.equal(copyButtons(panels()[0]).length, 0)
  assert.equal(tab.state.messages.at(-1).stepDetails.get('cached').detail, undefined)
  assert.match(treeText(panels()[1]), /补拉写入结果/)
  assert.match(treeText(panels()[2]), /详情加载失败/)
  assert.equal(auditRequests(tab).length, 3)
  view.byClass('detail-action', panels()[2]).find((button) => treeText(button) === '重试').props.onClick()
  await flush()
  assert.equal(auditRequests(tab).length, 4)
  pendingDetail.get('web:deferred')(
    auditResponse('4', 'web:deferred', auditTool('searchWeb', '{}', '重试取得输出')),
  )
  await flush()
  assert.match(treeText(panels()[2]), /重试取得输出/)
})

test('仅收到取消快照且历史读取失败时，本地收敛工具和构建，停止行不标红', async (t) => {
  const taskId = 'audit-cancel-snapshot'
  let snapshot = active(taskId)
  let records = oldHistory
  const tab = mountChat(t, {
    renderAudit: true,
    active: () => snapshot,
    history: () => records,
    cancel: () => response({ taskId, status: 'running' }),
  })
  await flush()
  const stream = tab.streams[0]
  stream.emit('status', '502-1', {
    taskId, phase: 'tool_running', itemId: 'tool', toolName: 'readFile', hasDetail: true,
    detail: auditTool('readFile', '{"path":"index.html"}'),
  })
  stream.emit('status', '502-2', { taskId, phase: 'tool_running', itemId: 'old-tool', toolName: 'writeFile' })
  stream.emit('status', '502-3', {
    taskId, phase: 'building', itemId: 'build', status: 'running', hasDetail: true,
    detail: { kind: 'build', stage: null, log: null },
  })
  await flush()
  const view = tab.auditView
  view.byClass('step-toggle')[0].props.onClick()
  view.byClass('step-toggle')[1].props.onClick()
  await flush()
  assert.equal(view.byClass('process-step-detail').length, 2)
  assert.match(treeText(view.byClass('process-step-detail')[0]), /执行中/)
  assert.match(treeText(view.byClass('process-step-detail')[1]), /执行中/)
  await tab.state.stopGeneration()
  snapshot = active(taskId, 'cancelled')
  records = businessError('历史暂不可用')
  tab.runTimers(5000)
  await flush()
  const message = tab.state.messages.at(-1)
  assert.equal(message.key, 'task:' + taskId + ':ai')
  assert.equal(message.process.outcome, 'cancelled')
  assert.deepEqual(message.process.entries.map(({ step }) => [step.status, step.hasDetail]), [
    ['cancelled', true], ['cancelled', false], ['cancelled', false],
  ])
  assert.deepEqual([...message.expandedDetailIds], ['tool'])
  assert.equal(view.byClass('step-toggle').length, 1)
  assert.equal(view.byClass('is-failed').length, 0)
  assert.doesNotMatch(treeText(view.root), /执行中/)
  assert.match(treeText(view.byClass('process-step-detail')[0]), /index\.html.*已停止/s)
})

test('打开的实时构建详情从执行中更新为具体阶段与完整日志', async (t) => {
  const taskId = 'audit-build'
  const tab = mountChat(t, {
    renderAudit: true,
    active: () => active(taskId),
    history: () => oldHistory,
  })
  await flush()
  const stream = tab.streams[0]
  const frame = { taskId, phase: 'building', itemId: 'build-1', hasDetail: true }
  stream.emit('status', '503-1', {
    ...frame, status: 'running', detail: { kind: 'build', stage: null, log: null },
  })
  await flush()
  const view = tab.auditView
  view.byClass('step-toggle')[0].props.onClick()
  await flush()
  assert.match(treeText(view.byClass('process-step-detail')[0]), /执行中/)
  stream.emit('status', '503-2', {
    ...frame, status: 'failed', summary: '构建失败',
    detail: { kind: 'build', stage: 'install', log: '安装阶段\n依赖解析出错' },
  })
  await flush()
  const panel = treeText(view.byClass('process-step-detail')[0])
  assert.match(panel, /安装依赖.*安装阶段\n依赖解析出错/)
  assert.doesNotMatch(panel, /执行中/)
  assert.equal(view.byClass('step-toggle')[0].props['aria-expanded'], true)
  assert.equal(view.byClass('is-failed').length, 1)
  assert.equal(auditRequests(tab).length, 0)
})

test('创作端其他作品只读访客无详情入口，管理员点击后才读取详情', async (t) => {
  const record = {
    ...stoppedProcess, outcome: 'success',
    items: [{ id: 'read', kind: 'tool', toolName: 'readFile', status: 'completed', hasDetail: true }],
  }
  for (const userRole of ['user', 'admin']) {
    const tab = mountChat(t, {
      renderAudit: true,
      user: { id: '789', userRole },
      active: () => assert.fail('非作品所有者不应订阅生成任务'),
      history: () => [{ ...row(2, 'ai', '已保存'), processRecord: record }, oldHistory[1]],
      detail: (messageId, stepId) => auditResponse(messageId, stepId, auditTool('readFile', '{}', '历史读取成功')),
    })
    await flush()
    const view = tab.auditView
    assert.equal(tab.state.isOwner, false)
    assert.equal(auditRequests(tab).length, 0)
    if (userRole === 'user') {
      assert.equal(view.byClass('step-toggle').length, 0)
      assert.equal(tab.state.workspaceError, '你没有权限查看此作品的对话。')
    } else {
      view.byClass('process-toggle')[0].props.onClick()
      await flush()
      assert.equal(auditRequests(tab).length, 0)
      view.byClass('step-toggle')[0].props.onClick()
      await flush()
      assert.equal(auditRequests(tab).length, 1)
      assert.match(treeText(view.byClass('process-step-detail')[0]), /历史读取成功/)
    }
  }
})

test('刷新恢复提交阶段，运行中 Enter 保留草稿，提交阶段禁止取消', async (t) => {
  const taskId = 'committing-task'
  const tab = mountChat(t, {
    active: () => active(taskId, 'committing'),
    history: () => oldHistory,
    cancel: () => assert.fail('交付中不得调用取消'),
    submit: () => assert.fail('运行中 Enter 不得重新提交'),
  })
  await flush()
  assert.equal(tab.state.stopLabel, '正在交付，无法停止')
  assert.equal(tab.state.messages.at(-1).process.liveTitle, '正在交付网站')
  tab.state.userInput = '下一轮'
  let prevented = false
  tab.state.handleChatKey({
    key: 'Enter',
    preventDefault() {
      prevented = true
    },
  })
  await tab.state.stopGeneration()
  assert.equal(prevented, true)
  assert.equal(tab.state.userInput, '下一轮')
  tab.streams[0].emit('status', '22-0', { taskId, phase: 'building', itemId: 'bld-1', attempt: 1 })
  assert.equal(tab.state.messages.at(-1).process.liveTitle, '正在交付网站')
  assert.equal(tab.state.messages.at(-1).process.entries.length, 1)
})

test('取消业务拒绝或网络失败时恢复按钮，交付竞态时切成禁用态', async (t) => {
  const answers = [
    () => businessError('暂时不能停止'),
    () => {
      throw new Error('网络连接断开')
    },
    () => businessError('任务正在交付', { code: 'TASK_COMMITTING' }),
  ]
  const tab = mountChat(t, {
    active: () => active('stop-errors'),
    history: () => oldHistory,
    cancel: (id, { timeout, signal }) => {
      assert.equal(id, 'stop-errors')
      assert.equal(timeout, 10_000)
      assert.ok(signal instanceof AbortSignal)
      return answers.shift()()
    },
  })
  await flush()
  for (const [expected, notice] of [
    ['停止生成', '暂时不能停止'],
    ['停止生成', '网络连接断开'],
    ['正在交付，无法停止', '任务正在交付'],
  ]) {
    const cancelling = tab.state.stopGeneration()
    assert.equal(tab.state.liveTask.cancelling, true)
    await cancelling
    assert.equal(tab.state.liveTask.cancelling, false)
    assert.equal(tab.state.stopLabel, expected)
    assert.deepEqual(tab.notices.at(-1), { text: notice, type: 'warning' })
    assert.deepEqual(tab.pendingTimers(), [])
  }
})

test('取消受理后 SSE 仍在线时只主动核对一次，并处理快照和历史读取失败', async (t) => {
  let snapshot = active('stop-timeout')
  let records = oldHistory
  let cancelCalls = 0
  const tab = mountChat(t, {
    renderWorkspace: true,
    active: () => snapshot,
    history: () => records,
    cancel: () => {
      cancelCalls++
      return response({ status: 'running' })
    },
  })
  await flush()
  assert.equal(tab.state.stopLabel, '停止生成')
  const { findAll } = tab.auditView
  const stoppingNotice = () =>
    findAll((node) => node.props.role === 'status' && treeText(node).includes('正在停止生成'))
  for (const { nextSnapshot, nextRecords, expected } of [
    { nextSnapshot: snapshot, nextRecords: oldHistory, expected: '生成仍在运行，可以重试停止' },
    {
      nextSnapshot: businessError('快照暂不可用'),
      nextRecords: oldHistory,
      expected: '取消状态待确认，请重试或刷新',
    },
    {
      nextSnapshot: snapshot,
      nextRecords: businessError('历史暂不可用'),
      expected: '取消状态待确认，请重试或刷新',
    },
  ]) {
    snapshot = nextSnapshot
    records = nextRecords
    const first = tab.state.stopGeneration()
    await tab.state.stopGeneration()
    await first
    assert.equal(tab.state.stopLabel, '正在停止生成')
    assert.equal(stoppingNotice().length, 1)
    assert.equal(tab.streams[0].readyState, 1)
    assert.deepEqual(tab.pendingTimers(), [5000])
    const requestCount = tab.requests.length
    tab.runTimers(5000)
    await flush()
    assert.equal(tab.state.stopLabel, '停止生成')
    assert.equal(stoppingNotice().length, 0)
    assert.deepEqual(tab.notices.at(-1), { text: expected, type: 'warning' })
    const newRequests = tab.requests.slice(requestCount)
    assert.equal(newRequests.filter(({ url }) => url.endsWith('/active')).length, 1)
    assert.ok(newRequests.every(({ timeout }) => timeout === 5000))
    assert.deepEqual(tab.pendingTimers(), [])
  }
  assert.equal(cancelCalls, 3)
  assert.equal(tab.streams.length, 1)
})

test('取消终态立即显示权威过程，多标签页同步并保留各自预览和草稿', async (t) => {
  const taskId = 'cancel-shared'
  let task = active(taskId)
  let records = [row(3, 'user', '本轮请求'), ...oldHistory]
  let resolveHistory
  let delayedHistory
  const server = {
    active: () => task,
    history: () => delayedHistory ?? records,
    cancel: () => response({ status: 'running' }),
  }
  const a = mountChat(t, server)
  const b = mountChat(t, server)
  await flush()
  a.state.userInput = '下一轮 A'
  b.state.userInput = '下一轮 B'
  await a.state.stopGeneration()
  await b.state.stopGeneration()
  for (const tab of [a, b]) {
    await flush()
    tab.streams[0].emit('status', '51-1', {
      taskId,
      phase: 'process_reply',
      itemId: 'older',
      text: '本地未保存',
    })
  }
  await flush()
  delayedHistory = new Promise((resolve) => {
    resolveHistory = resolve
  })
  task = active(taskId, 'cancelled')
  records = [{ ...row(4, 'ai', '已停止生成'), processRecord: stoppedProcess }, ...records]
  const buildResult = { success: false }
  for (const tab of [a, b]) {
    tab.streams[0].emit('cancelled', '51-2', {
      taskId,
      status: 'cancelled',
      processRecord: stoppedProcess,
      buildResult,
    })
    assert.equal(tab.text().at(-1), '已停止生成')
    const latest = tab.state.messages.at(-1)
    assert.deepEqual(latest.buildResult, buildResult)
    assert.deepEqual(latest.process.entries, stoppedProcess.items)
    assert.equal(latest.process.durationMs, 11_000)
    assert.equal(tab.state.previewUrl, preview)
    assert.deepEqual(tab.pendingTimers(), [])
  }
  const realtime = a.state.messages.at(-1).process
  resolveHistory(records)
  await flush()
  assert.equal(a.state.liveTask, undefined)
  assert.equal(b.state.liveTask, undefined)
  assert.equal(a.state.userInput, '下一轮 A')
  assert.equal(b.state.userInput, '下一轮 B')
  const refreshed = mountChat(t, server)
  await flush()
  assert.deepEqual(refreshed.state.messages.at(-1).process, realtime)
  assert.equal(refreshed.state.previewUrl, preview)
  assert.equal(refreshed.streams.length, 0)
})

test('取消终态丢失时一次核对找回已停止状态，过期事件也读取历史', async (t) => {
  for (const expired of [false, true]) {
    const taskId = 'stop-recover-' + expired
    let task = active(taskId)
    let records = [row(3, 'user', '本轮请求'), ...oldHistory]
    const tab = mountChat(t, {
      active: () => task,
      history: () => records,
      cancel: () => response({ status: 'running' }),
    })
    await flush()
    tab.streams[0].emit('message', '1-1', { taskId, d: '应被终态替换的临时文本' })
    await tab.state.stopGeneration()
    task = active(taskId, 'cancelled')
    records = [{ ...row(4, 'ai', '已停止生成'), processRecord: stoppedProcess }, ...records]
    if (expired) tab.streams[0].emit('status', '0-0', { taskId, phase: 'resync_required' })
    else tab.runTimers(5000)
    await flush()
    assert.equal(tab.state.isChatBusy, false)
    assert.equal(tab.text().at(-1), '已停止生成')
    assert.equal(tab.state.messages.at(-1).process.outcome, 'cancelled')
    assert.equal(tab.state.previewUrl, preview)
    assert.equal(tab.streams[0].readyState, 2)
    assert.deepEqual(tab.pendingTimers(), [])
  }
})

test('首页纯图创建只用返回 ID 导航并携带当前附件，工作区首轮补图不读公开详情', async (t) => {
  const image = attachment('1900000000000000081')
  const pushes = []
  const addRequests = []
  const toast = { warning: assert.fail, error: assert.fail }
  const home = evaluate(homeCode, {
    'vue-router': {
      useRouter: () => ({
        async push(value) {
          pushes.push(value)
        },
      }),
    },
    'ant-design-vue': { message: toast },
    '@ant-design/icons-vue': {},
    '@/stores/loginUser': { useLoginUserStore: () => ({ loginUser: { id: '456' } }) },
    '@/api/appController': {
      addApp: async (data) => {
        addRequests.push(data)
        return response(appId)
      },
      listMyAppVoByPage: async () => response({ records: [] }),
      listGoodAppVoByPage: async () => response({ records: [] }),
    },
    '@/components/AppCard.vue': {},
    '@/components/ImageAttachmentStrip.vue': {},
    '@/composables/useImageAttachments': evaluate(attachmentsCode, {
      '@/api/appTaskController': { uploadChatImage: async () => response(image) },
    }),
  }).default
  home.render = () => null
  const renderer = createRenderer({ createComment: () => ({}), insert() {}, remove() {} })
  const ui = renderer.createApp(home)
  t.after(() => ui.unmount())
  const state = ui.mount({}).$.setupState
  state.addFiles([imageFile()])
  await flush()
  await state.createApp()
  assert.deepEqual(addRequests, [{ initPrompt: '', initImageIds: [image.id] }])
  assert.deepEqual(pushes, [
    {
      name: '应用对话',
      params: { id: appId },
      state: { initialChat: { appId, attachments: [image] } },
    },
  ])

  for (const routerState of [
    pushes[0].state,
    undefined,
    { initialChat: { appId: 'other', attachments: [image] }, position: 2 },
  ]) {
    let records = []
    const tab = mountChat(t, {
      routerState,
      app: () => ({ initImages: [attachment('999')], initPrompt: '请根据图片生成网站' }),
      active: () => null,
      history: () => records,
      submit: (data) => {
        assert.equal(data.clientRequestId, 'init:' + appId)
        assert.deepEqual(data.imageIds, routerState === pushes[0].state ? [image.id] : undefined)
        records = [{ ...row(3, 'user', data.message), attachments: [image] }]
        return { taskId: 'init-image', status: 'running', reused: false, conflict: false }
      },
    })
    await flush()
    if (routerState === pushes[0].state) {
      assert.deepEqual(tab.state.messages[0].attachments, [image])
    } else {
      assert.equal(tab.streams.length, 0)
      assert.equal(tab.state.canStartInitial, true)
      if (routerState) assert.deepEqual(tab.browserHistory.state, { position: 2 })
      await tab.state.startInitial()
    }
    assert.equal(tab.browserHistory.state?.initialChat, undefined)
    tab.streams[0].emit('status', '11-1', {
      taskId: 'init-image',
      phase: 'process_reply',
      itemId: 'reply-1',
      text: '开始',
    })
    await flush()
    assert.deepEqual(tab.state.messages[0].attachments, [image])
    assert.equal(tab.state.messages[0].key, 'history:3')
    assert.equal(tab.state.messages.filter((entry) => entry.type === 'user').length, 1)
    assert.equal(tab.streams[0].readyState, 1)
  }
})

test('工作区纯图发送，重试复用请求 ID 而顺序变化生成新 ID，接受后保留刚编辑的新草稿', async (t) => {
  const first = attachment('1900000000000000081')
  const second = attachment('1900000000000000082')
  const requests = []
  let finish
  const tab = mountChat(t, {
    active: () => null,
    history: () => oldHistory,
    upload: (file) => response(file.name.startsWith('one') ? first : second),
    submit: (data) => {
      requests.push(data)
      if (requests.length < 3) return businessError('请求失败')
      return new Promise((resolve) => {
        finish = resolve
      })
    },
  })
  await flush()
  tab.state.addFiles([imageFile('one.png'), imageFile('two.png')])
  await tab.state.sendMessage()
  assert.equal(requests.length, 0)
  await flush()
  await tab.state.sendMessage()
  await tab.state.sendMessage()
  assert.equal(requests[0].message, '')
  assert.deepEqual(requests[0].imageIds, [first.id, second.id])
  assert.equal(requests[0].clientRequestId, requests[1].clientRequestId)

  tab.state.removeImage(tab.state.images[0].key)
  tab.state.addFiles([imageFile('one.png')])
  await flush()
  const sending = tab.state.sendMessage()
  assert.deepEqual(requests[2].imageIds, [second.id, first.id])
  assert.notEqual(requests[2].clientRequestId, requests[1].clientRequestId)
  tab.state.userInput = '等待提交时写的新草稿'
  finish({ taskId: 'image-task', status: 'running', conflict: false, reused: false })
  await sending
  assert.equal(tab.state.userInput, '等待提交时写的新草稿')
  assert.deepEqual(tab.state.readyImageIds, [second.id, first.id])
  assert.deepEqual(tab.state.messages.at(-2).attachments, [second, first])
})

test('上传失败的图片阻止工作区提交，重试成功后清除被接受的纯图草稿', async (t) => {
  const image = attachment('1900000000000000081')
  let attempts = 0
  let records = oldHistory
  const tab = mountChat(t, {
    active: () => null,
    history: () => records,
    upload: () => (++attempts === 1 ? businessError('图片上传失败') : response(image)),
    submit: (data) => {
      assert.deepEqual(data.imageIds, [image.id])
      assert.equal(data.message, '')
      records = [{ ...row(3, 'user', '请根据图片生成网站'), attachments: [image] }, ...records]
      return { taskId: 'image-retry', conflict: false, reused: false }
    },
  })
  await flush()
  tab.state.addFiles([imageFile()])
  await flush()
  assert.equal(tab.state.imagesFailed, true)
  await tab.state.sendMessage()
  assert.equal(tab.streams.length, 0)
  tab.state.retryImage(tab.state.images[0].key)
  await flush()
  await tab.state.sendMessage()
  assert.equal(tab.state.images.length, 0)
  tab.streams[0].emit('message', '20-1', { taskId: 'image-retry', d: '开始生成' })
  await flush()
  assert.deepEqual(tab.state.messages.at(-2).attachments, [image])
  assert.equal(tab.state.messages.at(-2).content, '请根据图片生成网站')
  assert.equal(tab.state.messages.length, 4)
})

test('成功与失败终态也使用权威过程，正式预览只在成功时切换', async (t) => {
  for (const [event, status] of [
    ['done', 'success'],
    ['business-error', 'failed'],
  ]) {
    const taskId = 'terminal-' + status
    let history = oldHistory
    let reconcile
    let resolveHistory
    const tab = mountChat(t, {
      active: () => active(taskId),
      history: () => reconcile ?? history,
    })
    await flush()
    const stream = tab.streams[0]
    stream.emit('status', '20-1', {
      taskId,
      phase: 'process_reply',
      itemId: 'partial-reply',
      text: '回放中的步骤',
    })
    await flush()
    const processRecord = { ...stoppedProcess, outcome: status }
    const buildResult = { success: status === 'success' }
    const finalSummary = '生成摘要'
    history = [{ ...row(3, 'ai', finalSummary), processRecord }, ...oldHistory]
    reconcile = new Promise((resolve) => {
      resolveHistory = resolve
    })
    stream.emit('message', '20-2', { taskId, d: finalSummary })
    stream.emit(event, '20-3', { taskId, status, processRecord, buildResult })
    const realtime = tab.state.messages.at(-1)
    assert.equal(realtime.content, finalSummary)
    assert.equal(realtime.process.outcome, status)
    assert.deepEqual(realtime.process.entries, processRecord.items)
    assert.deepEqual(realtime.buildResult, buildResult)
    const expectedPreview = status === 'success' ? preview + '?task=' + taskId : preview
    assert.equal(tab.state.previewUrl, preview)
    await flush()
    assert.equal(tab.state.previewUrl, expectedPreview)

    resolveHistory(history)
    await flush()
    assert.deepEqual(tab.state.messages.at(-1).process, realtime.process)
    assert.equal(tab.state.previewUrl, expectedPreview)
  }
})


test('实时过程默认展开，只在可见摘要开始时自动收起，失败后可按任务 UUID 交接', async (t) => {
  const taskId = 'ed975901-3abe-488a-ba15-4ebe747d5439'
  const otherId = 'c3709a17-3b76-41f8-9bcf-52af931d4d56'
  let records = [row(3, 'user', '本轮请求'), ...oldHistory]
  const tab = mountChat(t, { active: () => active(taskId), history: () => records })
  await flush()
  const stream = tab.streams[0]
  const reply = () => tab.state.messages.at(-1)
  assert.equal(reply().processOpen, true)
  stream.emit('status', '40-1', { taskId, phase: 'process_reply', itemId: 'r1', text: '**正在核对**' })
  stream.emit('message', '40-2', { taskId, d: '  \n' })
  stream.emit('status', '40-3', { taskId, phase: 'committing' })
  assert.equal(reply().processOpen, true)
  assert.equal(reply().content.trim(), '')
  assert.equal(reply().process.liveTitle, '正在交付网站')
  await flush()

  stream.emit('message', '40-4', { taskId, d: '部分摘要' })
  assert.equal(reply().processOpen, false)
  const failure = { ...stoppedProcess, outcome: 'failed' }
  records = [
    { ...row(6, 'ai', '相同摘要'), taskId: otherId, processRecord: failure },
    row(5, 'user', '另一轮请求'),
    { ...row(4, 'ai', '相同摘要'), taskId, processRecord: failure },
    ...records,
  ]
  stream.emit('business-error', '40-5', {
    taskId, status: 'failed', processRecord: failure, message: '构建失败',
  })
  assert.equal(reply().processOpen, true)
  assert.equal(reply().error, '构建失败')
  await flush()
  const saved = tab.state.messages.filter((entry) => entry.content === '相同摘要')
  assert.deepEqual(saved.map(({ processOpen, error }) => [processOpen, error]), [
    [true, '构建失败'],
    [false, undefined],
  ])
  assert.equal(tab.state.messages.length, 6)

  const refreshed = mountChat(t, { active: () => active(otherId, 'failed'), history: () => records })
  await flush()
  assert.deepEqual(
    refreshed.state.messages.filter((entry) => entry.process).map((entry) => entry.processOpen),
    [false, false],
  )
})

test('失败历史尚未出现或读取失败时保留实时结果，下次同步匹配且保留手动状态', async (t) => {
  const taskId = '65663d87-7a01-4e89-93eb-57e45609918f'
  const otherId = '24595c40-7586-4951-b1aa-3796d5dd4ed0'
  const firstPage = Array.from({ length: 10 }, (_, i) => ({
    ...row(20 - i, 'ai', '另一轮结果 ' + i),
    taskId: otherId,
  }))
  let records = firstPage
  let older = []
  const tab = mountChat(t, {
    active: () => active(taskId),
    history: ({ lastId }) => (lastId ? older : records),
  })
  await flush()
  const stream = tab.streams[0]
  const reply = () => tab.state.messages.at(-1)
  tab.state.setProcessOpen(reply(), false)
  stream.emit('message', '60-1', { taskId, d: '部分摘要' })
  await flush()
  records = businessError('历史暂不可用')
  const failure = { ...stoppedProcess, outcome: 'failed' }
  stream.emit('business-error', '60-2', {
    taskId, status: 'failed', processRecord: failure, message: '构建失败',
  })
  await flush()
  assert.equal(reply().content, '部分摘要')
  assert.equal(reply().processOpen, false)

  older = [{ ...row(10, 'ai', '构建失败\n\n最终摘要'), taskId, processRecord: failure }]
  tab.state.loadMoreHistory()
  await flush()
  const matches = tab.state.messages.filter((entry) => entry.process)
  assert.equal(matches.length, 1)
  assert.equal(matches[0].key, 'history:10')
  assert.equal(matches[0].processOpen, false)
  assert.equal(matches[0].error, undefined)
})


test('断线时另一轮接手且历史回读失败，旧过程只显示等待同步', async (t) => {
  const taskId = 'superseded'
  const nextTaskId = 'new-task'
  let snapshot = active(taskId)
  let records = [row(3, 'user', '旧任务'), ...oldHistory]
  const tab = mountChat(t, { active: () => snapshot, history: () => records })
  await flush()
  tab.streams[0].emit('status', '19-1', {
    taskId, phase: 'process_reply', itemId: 'reply-1', text: '正在核对页面',
  })
  await flush()
  snapshot = active(nextTaskId)
  records = businessError('历史暂不可用')
  tab.streams[0].disconnect(2)
  tab.runTimers()
  await flush()

  assert.equal(tab.streams.length, 2)
  const shown = tab.state.messages.filter((entry) => entry.process)
  assert.equal(shown.length, 2)
  assert.equal(shown[0].process.isLive, false)
  assert.equal(shown[0].process.pendingHistory, true)
  assert.equal(shown[0].process.outcome, undefined)
  assert.equal(shown[0].process.entries.length, 1)
  assert.equal(shown[1].process.isLive, true)
})

test('成功和主动停止都保留手动重开，未收到摘要的成功仍自动收起', async (t) => {
  for (const [event, outcome, reopen] of [
    ['done', 'success', true],
    ['cancelled', 'cancelled', true],
    ['done', 'success', false],
  ]) {
    const taskId = outcome + '-' + reopen
    const saved = { ...stoppedProcess, outcome }
    let records = oldHistory
    const tab = mountChat(t, { active: () => active(taskId), history: () => records })
    await flush()
    const stream = tab.streams[0]
    const reply = () => tab.state.messages.at(-1)
    assert.equal(reply().processOpen, true)
    if (reopen) {
      stream.emit('message', '11-1', { taskId, d: '已经' })
      assert.equal(reply().processOpen, false)
      tab.state.setProcessOpen(reply(), true)
      stream.emit('message', '11-2', { taskId, d: '完成' })
      assert.equal(reply().processOpen, true)
      await flush()
    }
    const savedContent = outcome === 'cancelled' ? '' : '最终正文'
    records = [{ ...row(3, 'ai', savedContent), taskId, processRecord: saved }, ...oldHistory]
    stream.emit(event, '11-3', { taskId, status: outcome, processRecord: saved })
    assert.equal(reply().processOpen, reopen)
    await flush()
    assert.equal(reply().key, 'history:3')
    assert.equal(reply().processOpen, reopen)
    assert.equal(reply().content, outcome === 'cancelled' ? '已停止生成' : '最终正文')
  }
})

test('旧历史接口仅在唯一新记录与 SSE 权威过程匹配时继承手动状态', async (t) => {
  for (const matchingRows of [0, 1, 2]) {
    const taskId = 'legacy-' + matchingRows
    const saved = { ...stoppedProcess, outcome: 'success' }
    const sameRecord = {
      ...Object.fromEntries(Object.entries(saved).reverse()),
      items: saved.items.map((item) => Object.fromEntries(Object.entries(item).reverse())),
    }
    const unrelated = { ...saved, durationMs: saved.durationMs + 1 }
    let records = [{ ...oldHistory[0], processRecord: saved }, oldHistory[1]]
    const tab = mountChat(t, { active: () => active(taskId), history: () => records })
    await flush()
    const stream = tab.streams[0]
    tab.state.setProcessOpen(tab.state.messages.at(-1), true)
    records = [
      { ...row(4, 'ai', '相同正文'), processRecord: matchingRows === 2 ? saved : unrelated },
      { ...row(3, 'ai', '相同正文'), processRecord: matchingRows ? sameRecord : unrelated },
      ...records,
    ]
    stream.emit('done', '12-1', { taskId, status: 'success', processRecord: saved })
    await flush()
    assert.deepEqual(tab.state.messages.map(({ key, processOpen }) => [key, processOpen]), [
      ['history:1', false],
      ['history:2', false],
      ['history:3', matchingRows === 1],
      ['history:4', false],
    ])
  }
})

test('断线快照只认已提交的本任务，另一轮先落库时使用原 UUID 对应的历史终态', async (t) => {
  const taskId = '8df8ee1d-1367-43c3-a39b-1ec564ff0830'
  const otherId = '10527a06-3ebe-41a3-a63b-945130ef886b'
  let snapshot = active(taskId)
  let records = [row(3, 'user', '本轮请求'), ...oldHistory]
  const tab = mountChat(t, { active: () => snapshot, history: () => records })
  await flush()
  const stream = tab.streams[0]
  stream.emit('message', '15-1', { taskId, d: '部分摘要' })
  assert.equal(tab.state.messages.at(-1).processOpen, false)
  await flush()

  snapshot = { ...active(taskId, 'failed'), resultCommitted: false }
  stream.disconnect(2)
  tab.runTimers()
  await flush()
  assert.equal(tab.state.isGenerating, true)
  assert.equal(tab.state.messages.at(-1).process.isLive, true)
  assert.equal(tab.state.messages.at(-1).processOpen, false)

  snapshot = active(otherId, 'cancelled')
  records = [
    { ...row(6, 'ai', '另一个任务停止'), taskId: otherId, processRecord: stoppedProcess },
    row(5, 'user', '另一轮请求'),
    { ...row(4, 'ai', '本轮失败'), taskId, processRecord: { ...stoppedProcess, outcome: 'failed' } },
    ...records,
  ]
  tab.runTimers()
  await flush()
  assert.equal(tab.state.isGenerating, false)
  const saved = tab.state.messages.filter((entry) => entry.process)
  assert.deepEqual(saved.map(({ key, process, processOpen }) => [key, process.outcome, processOpen]), [
    ['history:4', 'failed', true],
    ['history:6', 'cancelled', false],
  ])
})

test('SSE 过期提示导致完整回放时，不会再次关闭用户展开的过程', async (t) => {
  const taskId = 'replay-manual'
  const records = [row(3, 'user', '本轮请求'), ...oldHistory]
  const tab = mountChat(t, { active: () => active(taskId), history: () => records })
  await flush()
  const stream = tab.streams[0]
  const reply = () => tab.state.messages.at(-1)
  stream.emit('message', '16-1', { taskId, d: '摘要' })
  assert.equal(reply().processOpen, false)
  tab.state.setProcessOpen(reply(), true)
  await flush()
  stream.emit('status', '0-0', { taskId, phase: 'resync_required' })
  await flush()
  const replay = tab.streams[1]
  assert.equal(replay.url.searchParams.get('lastEventId'), null)
  assert.equal(reply().content, '')
  assert.equal(reply().processOpen, true)
  replay.emit('message', '16-1', { taskId, d: '摘要' })
  assert.equal(reply().content, '摘要')
  assert.equal(reply().processOpen, true)
})


test('历史已写入而 SSE 仍在交付阶段时，同一轮只显示一个助手气泡', async (t) => {
  const taskId = '162c834f-2523-4cf5-92ef-19d37e4defa9'
  const processRecord = { ...stoppedProcess, outcome: 'success' }
  const records = [
    { ...row(4, 'ai', '已完成'), taskId, processRecord },
    row(3, 'user', '本轮请求'),
    ...oldHistory,
  ]
  let history = records
  const tab = mountChat(t, { active: () => active(taskId, 'committing'), history: () => history })
  await flush()
  const keys = () => tab.state.messages.map(({ key }) => key)
  const pending = ['history:1', 'history:2', 'history:3', 'task:' + taskId + ':ai']
  assert.deepEqual(keys(), pending)
  let resolveHistory
  history = new Promise((resolve) => { resolveHistory = resolve })
  tab.streams[0].emit('done', '17-1', {
    taskId, status: 'success', content: records[0].message, processRecord,
  })
  assert.deepEqual(keys(), pending)
  resolveHistory(records)
  await flush()
  assert.deepEqual(keys(), ['history:1', 'history:2', 'history:3', 'history:4'])
})


test('记忆结算在三种终态使用服务端正文和过程，历史接管时同一任务只显示一次', async (t) => {
  for (const [event, outcome, taskStatus, message, summary] of [
    ['done', 'success', 'succeeded', '网站已更新。', '个人偏好已更新'],
    ['business-error', 'failed', 'failed', '构建失败', '个人偏好变更已丢弃'],
    ['cancelled', 'cancelled', 'cancelled', '已停止生成', '个人偏好变更已丢弃'],
  ]) {
    const taskId = 'memory-' + outcome
    const content = message + '\n\n' + summary + '。'
    const memory = { id: 'memory-preference', kind: 'tool', toolName: 'agentMemory' }
    const status = outcome === 'success' ? 'completed' : 'failed'
    const processRecord = { ...stoppedProcess, outcome, items: [{ ...memory, status, summary }] }
    const requestRow = row(3, 'user', '改网站并记住我的长期偏好')
    const finalRow = { ...row(4, 'ai', content), taskId, processRecord }
    let snapshot = active(taskId)
    let history = [requestRow, ...oldHistory]
    const tab = mountChat(t, {
      active: () => snapshot,
      history: () => history,
      cancel: () => response({ status: 'running' }),
    })
    await flush()
    let stream = tab.streams[0]
    const stage = {
      taskId, phase: 'tool_running', itemId: memory.id, toolName: memory.toolName,
      summary: '已暂存个人偏好变更',
    }
    stream.emit('status', '31-1', stage)
    const reply = () => tab.state.messages.at(-1)
    assert.equal(reply().process.entries[0].step.summary, stage.summary)
    await flush()

    if (outcome === 'cancelled') {
      stream.emit('status', '0-0', { taskId, phase: 'resync_required' })
      await flush()
      stream = tab.streams[1]
      stream.emit('status', '31-1', stage)
      stream.emit('status', '31-1', stage)
      assert.equal(reply().process.entries.length, 1)
      await tab.state.stopGeneration()
    } else {
      stream.emit('message', '31-2', { taskId, d: '这段是模型流式正文' })
    }
    tab.state.setProcessOpen(reply(), true)

    snapshot = active(taskId, taskStatus)
    let resolveHistory
    history = new Promise((resolve) => { resolveHistory = resolve })
    const terminal = { taskId, status: outcome, content, processRecord }
    stream.emit(event, '31-3', terminal)
    stream.emit(event, '31-3', terminal)
    assert.equal(reply().content, content)
    assert.equal(reply().error, undefined)
    assert.equal(reply().process.outcome, outcome)
    assert.equal(reply().process.entries.length, 1)
    assert.equal(reply().process.entries[0].step.summary, summary)
    assert.equal(reply().processOpen, true)

    history = [finalRow, requestRow, ...oldHistory]
    resolveHistory(history)
    await flush()
    assert.deepEqual(tab.text(), ['创建网站', '旧预览已交付', requestRow.message, content])
    assert.equal(reply().key, 'history:4')
    assert.equal(reply().process.entries[0].step.summary, summary)
    assert.equal(reply().processOpen, true)

    const refreshed = mountChat(t, { active: () => snapshot, history: () => history })
    await flush()
    assert.equal(refreshed.streams.length, 0)
    assert.deepEqual(refreshed.text(), tab.text())
    assert.deepEqual(refreshed.state.messages.at(-1).process, reply().process)
    assert.equal(refreshed.state.messages.at(-1).processOpen, false)
  }
})

test('暂存后断线错过取消终态，回源读取已保存的记忆丢弃说明', async (t) => {
  const taskId = 'memory-cancel-snapshot'
  const requestRow = row(3, 'user', '更新页面并记住偏好')
  const content = '已停止生成\n\n个人偏好变更已丢弃。'
  const memory = { id: 'memory', kind: 'tool', toolName: 'agentMemory' }
  const processRecord = {
    ...stoppedProcess,
    items: [{ ...memory, status: 'failed', summary: '个人偏好变更已丢弃' }],
  }
  let snapshot = active(taskId)
  let records = [requestRow, ...oldHistory]
  const tab = mountChat(t, { active: () => snapshot, history: () => records })
  await flush()
  const stream = tab.streams[0]
  stream.emit('status', '32-1', {
    taskId, phase: 'tool_running', itemId: memory.id, toolName: memory.toolName, summary: '已暂存',
  })
  await flush()

  snapshot = active(taskId, 'cancelled')
  records = [{ ...row(4, 'ai', content), taskId, processRecord }, ...records]
  stream.disconnect(2)
  tab.runTimers()
  await flush()
  assert.equal(tab.state.isGenerating, false)
  assert.deepEqual(tab.text(), ['创建网站', '旧预览已交付', requestRow.message, content])
  assert.equal(tab.state.messages.at(-1).process.entries[0].step.summary, '个人偏好变更已丢弃')
})
