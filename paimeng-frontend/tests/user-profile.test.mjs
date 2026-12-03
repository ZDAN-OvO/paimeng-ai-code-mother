import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import { compileScript, parse } from '@vue/compiler-sfc'
import ts from 'typescript'
import { createRenderer, proxyRefs } from 'vue'

const require = createRequire(import.meta.url)

function load(path, imports = {}, globals = {}) {
  const source = readFileSync(new URL('../src/' + path, import.meta.url), 'utf8')
  const script = path.endsWith('.vue')
    ? compileScript(parse(source).descriptor, { id: path }).content
    : source
  const code = ts.transpileModule(script, {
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

const names = load('utils/profileName.ts')
const { getAvatarCrop } = load('utils/avatarCrop.ts')

test('昵称按扩展字素簇计数并校验码点和不可见字符，默认头像显示第一个可见字素簇', () => {
  const family = '👩🏽‍👩🏻‍👧🏿‍👧🏼'
  const name = ' \uFEFF\u3000' + family + '张e\u0301🇨🇳 \n'
  assert.equal(names.countProfileNameCharacters(name), 4)
  assert.equal(names.profileAvatarCharacter(name), family)
  assert.equal(names.profileAvatarCharacter('\u200B\u0301' + family), family)
  assert.equal(names.profileAvatarCharacter('e\u0301Alice'), 'e\u0301')
  assert.equal(names.profileAvatarCharacter('\u200B\u200D'), 'U')
  assert.equal(names.validateProfileName(name), '')
  assert.equal(names.validateProfileName('👩‍🔬'.repeat(20)), '')
  assert.match(names.validateProfileName('👩‍🔬'.repeat(21)), /20 个可见字符/)
  assert.equal(names.validateProfileName('A' + '\u0301'.repeat(255)), '')
  assert.match(names.validateProfileName('A' + '\u0301'.repeat(256)), /存储长度/)
  assert.match(names.validateProfileName(' \uFEFF\u3000'), /请输入昵称/)
  assert.match(names.validateProfileName('A\u007F明'), /控制字符/)
  assert.match(names.validateProfileName('A\uD800'), /无效字符/)
  assert.match(names.validateProfileName('\u200D\u0301'), /至少.*可见字符/)
  for (const name of ['A\u200B', 'A\uFEFFB', 'A\u202EB', 'A\u{E0067}']) {
    assert.match(names.validateProfileName(name), /无效字符/)
  }
  assert.equal(names.validateProfileName('علی\u200Cرضا'), '')
  assert.equal(names.validateProfileName('🏴\u{E0067}\u{E0062}\u{E0073}\u{E0063}\u{E0074}\u{E007F}'), '')
})

test('横图和竖图裁剪范围始终是原图以内的正方形', () => {
  assert.deepEqual(getAvatarCrop(600, 400, 1, { x: 300, y: 200 }), { x: 100, y: 0, size: 400 })
  assert.deepEqual(getAvatarCrop(400, 600, 1, { x: 200, y: 300 }), { x: 0, y: 100, size: 400 })
  assert.deepEqual(getAvatarCrop(600, 400, 2, { x: -200, y: 900 }), { x: 0, y: 200, size: 200 })
  assert.deepEqual(getAvatarCrop(400, 600, 4, { x: 800, y: -20 }), { x: 300, y: 0, size: 100 })
})

test('资料使用规定的 multipart 字段，改密使用独立 JSON 请求', () => {
  const calls = []
  const { saveUserProfile, changeUserPassword, profileRequestError } = load('api/userProfile.ts', {
    '@/request': { default: { post: (...args) => calls.push(args) } },
  })
  const file = new File(['crop'], 'avatar.png', { type: 'image/png' })
  saveUserProfile('派蒙', { mode: 'KEEP' })
  saveUserProfile('派蒙', { mode: 'DEFAULT' })
  saveUserProfile('派蒙', { mode: 'UPLOAD', file })
  const body = { currentPassword: 'old-pass', newPassword: 'new-pass', confirmPassword: 'new-pass' }
  changeUserPassword(body)
  assert.deepEqual(
    calls.slice(0, 2).map(([path, form]) => [path, [...form.entries()]]),
    [
      [
        '/user/profile',
        [
          ['userName', '派蒙'],
          ['avatarMode', 'KEEP'],
        ],
      ],
      [
        '/user/profile',
        [
          ['userName', '派蒙'],
          ['avatarMode', 'DEFAULT'],
        ],
      ],
    ],
  )
  assert.equal(calls[2][0], '/user/profile')
  assert.deepEqual(
    [...calls[2][1].entries()],
    [
      ['userName', '派蒙'],
      ['avatarMode', 'UPLOAD'],
      ['file', file],
    ],
  )
  assert.deepEqual(calls[3], ['/user/change-password', body])
  assert.equal(
    profileRequestError(
      {
        isAxiosError: true,
        response: { data: { message: '暂未开放修改密码' } },
      },
      '请求失败',
    ),
    '暂未开放修改密码',
  )
})

test('个人资料守卫等登录查询，匿名用户进入登录页，登录用户可以进入', async () => {
  let guard
  let finish
  let fetches = 0
  const store = {
    loginUser: { userName: '未登录' },
    fetchLoginUser() {
      fetches++
      return new Promise((resolve) => {
        finish = resolve
      })
    },
  }
  load('access.ts', {
    '@/stores/loginUser': { useLoginUserStore: () => store },
    '@/router': {
      default: {
        beforeEach: (callback) => {
          guard = callback
        },
      },
    },
    'ant-design-vue': { message: { warning() {} } },
  })
  const profile = {
    path: '/user/profile',
    fullPath: '/user/profile',
    meta: { requiresLogin: true },
  }
  const first = guard(profile)
  const second = guard(profile)
  assert.equal(fetches, 1)
  finish()
  const redirect = { path: '/user/login', query: { redirect: '/user/profile' } }
  assert.deepEqual(await first, redirect)
  assert.deepEqual(await second, redirect)
  store.loginUser = { id: 1, userRole: 'user' }
  assert.equal(await guard(profile), undefined)
})

function mountComponent(component, props = {}) {
  let bindings
  const renderer = createRenderer({
    createComment: () => ({}),
    insert() {},
    remove() {},
  })
  const app = renderer.createApp(
    {
      ...component,
      setup(props, context) {
        const result = component.setup(props, context)
        bindings = proxyRefs(result)
        return result
      },
      render: () => null,
    },
    props,
  )
  app.mount({})
  return { bindings, unmount: () => app.unmount() }
}

test('裁剪取消保留旧选择，保存失败可重试同一裁剪成品，成功同步顶栏资料', async () => {
  const store = {
    loginUser: { id: 1, userName: '旧昵称', userAvatar: 'https://example.test/old.png' },
    setLoginUser(data) {
      this.loginUser = data
    },
  }
  const open = []
  const released = []
  const calls = []
  let result
  const component = load(
    'pages/user/UserProfilePage.vue',
    {
      'ant-design-vue': { message: { success() {} } },
      '@/api/userProfile': {
        async saveUserProfile(...args) {
          calls.push(args)
          return { data: result }
        },
      },
      '@/components/UserAvatar.vue': {},
      '@/stores/loginUser': { useLoginUserStore: () => store },
      '@/utils/profileName': names,
      './AvatarCropModal.vue': {},
      './ChangePasswordForm.vue': {},
      './ProfileMemorySection.vue': {},
    },
    {
      URL: {
        createObjectURL(file) {
          open.push(file)
          return 'blob:' + file.name
        },
        revokeObjectURL(url) {
          released.push(url)
        },
      },
      document: { getElementById: () => null },
    },
  ).default
  const { bindings, unmount } = mountComponent(component)
  const choose = (file) => bindings.openCrop({ currentTarget: { files: [file], value: file.name } })
  const original = new File(['original'], 'original.jpg', { type: 'image/jpeg' })
  const cropped = new File(['crop'], 'avatar.png', { type: 'image/png' })

  choose(original)
  assert.equal(bindings.preview, store.loginUser.userAvatar)
  bindings.useCrop(cropped)
  choose(original)
  await bindings.closeCrop()
  assert.equal(bindings.preview, 'blob:avatar.png')
  assert.deepEqual(open, [cropped])
  assert.equal(calls.length, 0)

  bindings.form.userName = ' 新昵称 '
  result = { code: 50001, message: '头像保存失败' }
  await bindings.save()
  assert.equal(bindings.saveError, '头像保存失败')
  assert.equal(bindings.preview, 'blob:avatar.png')
  assert.equal(store.loginUser.userName, '旧昵称')

  result = {
    code: 0,
    data: { id: 1, userName: '新昵称', userAvatar: 'https://example.test/new.png' },
  }
  await bindings.save()
  assert.deepEqual(calls, [
    ['新昵称', { mode: 'UPLOAD', file: cropped }],
    ['新昵称', { mode: 'UPLOAD', file: cropped }],
  ])
  assert.equal(bindings.preview, result.data.userAvatar)
  assert.equal(store.loginUser, result.data)
  assert.deepEqual(released, ['blob:avatar.png'])

  bindings.setAvatar({ mode: 'DEFAULT' })
  assert.equal(bindings.preview, undefined)
  result = { code: 0, data: { id: 1, userName: '新昵称', userAvatar: null } }
  await bindings.save()
  assert.deepEqual(calls[2], ['新昵称', { mode: 'DEFAULT' }])
  assert.equal(bindings.preview, null)
  unmount()
})

test('改密失败保留当前会话，成功清空会话和字段后跳转登录', async () => {
  const store = {
    loginUser: { id: 1, userName: '派蒙' },
    clearLoginUser() {
      this.loginUser = { userName: '未登录' }
    },
  }
  const paths = []
  let result
  const component = load('pages/user/ChangePasswordForm.vue', {
    'vue-router': {
      useRouter: () => ({
        replace(path) {
          assert.equal(store.loginUser.id, undefined)
          paths.push(path)
        },
      }),
    },
    'ant-design-vue': { message: { success() {} } },
    '@ant-design/icons-vue': {},
    '@/api/userProfile': { changeUserPassword: async () => ({ data: result }) },
    '@/stores/loginUser': { useLoginUserStore: () => store },
  }).default
  const { bindings, unmount } = mountComponent(component, { disabled: false })
  Object.assign(bindings.form, {
    currentPassword: 'old-pass',
    newPassword: 'new-pass',
    confirmPassword: 'wrong-pass',
  })
  await assert.rejects(
    bindings.validateConfirmation(null, bindings.form.confirmPassword),
    /两次输入密码不一致/,
  )
  bindings.form.confirmPassword = bindings.form.newPassword

  result = { code: 50001, message: '暂未开放修改密码' }
  await bindings.submit()
  assert.equal(bindings.submitError, '暂未开放修改密码')
  assert.equal(store.loginUser.id, 1)
  assert.deepEqual(paths, [])

  result = { code: 0, data: true }
  await bindings.submit()
  assert.deepEqual(paths, ['/user/login'])
  assert.deepEqual(bindings.form, { currentPassword: '', newPassword: '', confirmPassword: '' })
  unmount()
})

test('记忆编辑遇到业务或网络失败保留草稿，覆盖保存不影响另一段编辑', async () => {
  const calls = []
  const warnings = []
  let response = { code: 50001, message: '正在停写维护' }
  const component = load(
    'pages/user/ProfileMemorySection.vue',
    {
      'ant-design-vue': { message: { success() {}, warning: (value) => warnings.push(value) } },
      '@/api/userProfile': {
        async getProfileMemory() {
          return {
            data: {
              code: 0,
              data: {
                userPreference: { text: '旧偏好', version: '9007199254740993' },
                userPortrait: { text: '旧画像', version: '1' },
              },
            },
          }
        },
        async saveProfileMemory(...args) {
          calls.push(args)
          if (response instanceof Error) throw response
          return { data: response }
        },
        profileRequestError: (_, fallback) => fallback,
      },
    },
    { document: { getElementById: () => null } },
  ).default
  const { bindings, unmount } = mountComponent(component)
  await Promise.resolve()
  assert.equal(bindings.loading, false)
  const { state } = bindings
  const preference = state.userPreference
  const portrait = state.userPortrait
  await bindings.startEdit('userPreference')
  await bindings.startEdit('userPortrait')
  preference.draft = '新偏好'
  portrait.draft = '未提交画像'
  await bindings.saveDraft('userPreference')
  assert.equal(preference.draft, '新偏好')
  assert.equal(preference.error, '正在停写维护')
  assert.equal(preference.document.text, '旧偏好')

  response = new Error('network')
  await bindings.saveDraft('userPreference')
  assert.equal(preference.draft, '新偏好')
  assert.match(preference.error, /检查网络/)

  preference.draft = '测'.repeat(1366)
  await bindings.saveDraft('userPreference')
  assert.equal(calls.length, 2)
  assert.match(bindings.counter(preference.draft), /超出上限/)
  assert.match(bindings.counter('\u00a0\u0085\t'), /清空/)

  preference.draft = '新偏好'
  response = { code: 0, data: { text: '新偏好', version: '9007199254740995', overwritten: true } }
  await bindings.saveDraft('userPreference')
  assert.deepEqual(calls.at(-1), ['userPreference', '新偏好', '9007199254740993'])
  assert.equal(preference.draft, null)
  assert.deepEqual(preference.document, { text: '新偏好', version: '9007199254740995' })
  assert.equal(portrait.draft, '未提交画像')
  assert.match(warnings[0], /覆盖/)
  unmount()
})
