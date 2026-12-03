import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'

const source = readFileSync(new URL('../src/config/env.ts', import.meta.url), 'utf8')
const compiled = ts.transpileModule(source.replaceAll('import.meta.env', 'environment'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2021 },
}).outputText

function loadEnv(environment = {}, origin = 'http://localhost:5173') {
  const exports = {}
  new Function('require', 'exports', 'environment', 'window', compiled)(
    () => ({ CodeGenTypeEnum: { VUE_PROJECT: 'vue_project' } }),
    exports,
    environment,
    { location: { origin } },
  )
  return exports
}

test('开发配置和生产默认值采用同一可直接加载相对资源的部署地址', () => {
  const developmentValue = readFileSync(new URL('../.env.development', import.meta.url), 'utf8')
    .match(/^VITE_DEPLOY_DOMAIN=(.*)$/m)?.[1]
  assert.ok(developmentValue)
  for (const env of [loadEnv(), loadEnv({ VITE_DEPLOY_DOMAIN: developmentValue })]) {
    assert.equal(env.getDeployUrl('s1gSxD'), 'http://127.0.0.1/s1gSxD/')
  }
})

test('自定义部署来源允许尾斜杠并保留部署键', () => {
  for (const base of ['https://sites.example.test:8443', 'https://sites.example.test:8443/']) {
    const env = loadEnv({ VITE_DEPLOY_DOMAIN: base })
    assert.equal(env.getDeployUrl('legacy_Key-123'), 'https://sites.example.test:8443/legacy_Key-123/')
    assert.equal(env.getDeployUrl('../another-site'), '')
  }
})

test('同一主机的其他端口不能充当独立的发布来源', () => {
  const apiHost = loadEnv({
    VITE_DEPLOY_DOMAIN: 'https://api.example.test:8443',
    VITE_API_BASE_URL: 'https://api.example.test:8123/api',
  })
  const pageHost = loadEnv(
    { VITE_DEPLOY_DOMAIN: 'http://studio.example.test:8443', VITE_API_BASE_URL: '/api' },
    'https://studio.example.test',
  )
  for (const env of [apiHost, pageHost]) {
    assert.equal(env.getDeployBaseUrl(), '')
    assert.equal(env.getDeployUrl('s1gSxD'), '')
  }
})

test('拒绝协议、凭据、查询、片段或路径不符合要求的发布配置', () => {
  for (const base of [
    '',
    '//sites.example.test',
    'ftp://sites.example.test',
    'https://fixture:fixture@sites.example.test',
    'https://@sites.example.test',
    'https://sites.example.test?',
    'https://sites.example.test#',
    'https://sites.example.test/path',
    'https://sites.example.test/.',
    'https://sites.example.test//',
    'https://sites.example.test:65536',
  ]) {
    assert.equal(loadEnv({ VITE_DEPLOY_DOMAIN: base }).getDeployUrl('s1gSxD'), '', base)
  }
})

test('固定预览只接受规范路径，并使用静态主机而非 API 或发布主机', () => {
  const path = '/api/static/v/0a547327-e3fe-401a-9310-52a38774ad1a/'
  const env = loadEnv({
    VITE_STATIC_BASE_URL: 'https://preview.example.test:8443/api/static',
    VITE_API_BASE_URL: 'https://api.example.test/api',
    VITE_DEPLOY_DOMAIN: 'https://publish.example.test',
  })
  assert.equal(env.getVersionedPreviewUrl(path), 'https://preview.example.test:8443' + path)
  for (const invalid of [
    'https://preview.example.test' + path,
    '//other.example.test' + path,
    ' ' + path,
    path + '\n',
    path + '?credential=fixture',
    path + '#',
    path + 'index.html',
    path.slice(0, -1),
    path.replace('/v/', '/v/../v/'),
    path.replace('/v/', '/v%2f'),
    path.replace('0a54', '0A54'),
    path.replace('0a54', 'a54'),
    path.replace('/v/', '\\v\\'),
    null,
    {},
  ]) {
    assert.equal(env.getVersionedPreviewUrl(invalid), '')
  }
})

test('固定预览拒绝带凭据的静态配置和复用平台主机的配置', () => {
  const path = '/api/static/v/0a547327-e3fe-401a-9310-52a38774ad1a/'
  const options = { VITE_API_BASE_URL: 'https://api.example.test/api' }
  for (const base of [
    'https://user:fixture-password@preview.example.test/api/static',
    'https://@preview.example.test/api/static',
    'https://preview.example.test/api/static?',
    'https://preview.example.test/api/static#',
    'https://api.example.test.:8443/api/static',
    'http://localhost.:8123/api/static',
    'ftp://preview.example.test/api/static',
    '/api/static',
  ]) {
    assert.equal(loadEnv({ ...options, VITE_STATIC_BASE_URL: base }).getVersionedPreviewUrl(path), '')
  }
})
