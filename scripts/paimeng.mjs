#!/usr/bin/env node
// 管理当前检出的开发服务。启动时可补齐所需的共享中间件，停止时保留它们。
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { once } from 'node:events'
import {
  closeSync,
  existsSync,
  mkdirSync,
  openSync,
  readFileSync,
  readSync,
  readdirSync,
  renameSync,
  rmSync,
  statSync,
  watchFile,
  writeFileSync,
} from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import net from 'node:net'
import { acquireLifecycleLock } from './paimeng-lifecycle-lock.mjs'

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const LOG_DIR = join(ROOT, 'tmp', 'logs')
const LOCK_FILE = join(LOG_DIR, 'lifecycle.lock')
const IS_WIN = process.platform === 'win32'
const COMPOSE_FILE = join(ROOT, 'deploy', 'compose.local.yml')
const COMPOSE_PROJECT = 'paimeng-dev-' + createHash('sha256').update(ROOT.toLowerCase()).digest('hex').slice(0, 12)
const COLORS = process.stdout.isTTY
  ? { red: '\u001b[31m', green: '\u001b[32m', yellow: '\u001b[33m', dim: '\u001b[2m', reset: '\u001b[0m' }
  : { red: '', green: '', yellow: '', dim: '', reset: '' }

const SERVICES = {
  backend: {
    label: 'Java 后端',
    dir: 'paimeng-backend',
    port: 8123,
    health: 'http://localhost:8123/api/health/',
    pidFile: join(LOG_DIR, 'backend.pid'),
    logFile: join(LOG_DIR, 'backend.log'),
  },
  agent: {
    label: 'Python Agent',
    dir: 'paimeng-agent-service',
    port: 8000,
    health: 'http://127.0.0.1:8000/health',
    pidFile: join(LOG_DIR, 'agent-service.pid'),
    logFile: join(LOG_DIR, 'agent-service.log'),
  },
  frontend: {
    label: '前端 Vite',
    dir: 'paimeng-frontend',
    port: 5173,
    health: 'http://localhost:5173/',
    pidFile: join(LOG_DIR, 'frontend.pid'),
    logFile: join(LOG_DIR, 'frontend.log'),
  },
}
const SERVICE_ORDER = ['backend', 'agent', 'frontend']
const ALIASES = {
  java: 'backend',
  backend: 'backend',
  python: 'agent',
  agent: 'agent',
  py: 'agent',
  frontend: 'frontend',
  web: 'frontend',
  fe: 'frontend',
}

const MIDDLEWARE = [
  { name: 'PostgreSQL', port: 5432, required: true, service: 'postgres' },
  { name: 'Redis', port: 6379, required: true, service: 'redis' },
  { name: 'SearXNG', port: 8080, required: false, service: 'searxng', health: 'http://127.0.0.1:8080/healthz' },
  { name: 'Nginx', port: 80, required: false, service: 'nginx' },
]

const sleep = ms => new Promise(done => setTimeout(done, ms))
const ok = text => `${COLORS.green}${text}${COLORS.reset}`
const warn = text => `${COLORS.yellow}${text}${COLORS.reset}`
const bad = text => `${COLORS.red}${text}${COLORS.reset}`
const dim = text => `${COLORS.dim}${text}${COLORS.reset}`

function fail(message) {
  throw new Error(message)
}

function ensureLogDir() {
  mkdirSync(LOG_DIR, { recursive: true })
}

function readState(service) {
  let content
  try {
    content = readFileSync(SERVICES[service].pidFile, 'utf8')
  } catch (error) {
    if (error.code === 'ENOENT') return null
    throw error
  }
  const state = JSON.parse(content)
  // 旧记录只有 PID，保留它供排查，不把它当作进程归属凭证。
  if (Number.isSafeInteger(state) && state > 0) return { pid: state, startedAt: null }
  if (Number.isSafeInteger(state?.pid) && state.pid > 0 && typeof state.startedAt === 'string' && state.startedAt) {
    return state
  }
  fail(`${SERVICES[service].label} 的进程记录格式无效：${SERVICES[service].pidFile}`)
}

function isAlive(pid) {
  if (!pid) return false
  try {
    process.kill(pid, 0)
    return true
  } catch (error) {
    if (error.code === 'ESRCH') return false
    throw error
  }
}

function processStartedAt(pid) {
  if (!isAlive(pid)) return null
  const result = IS_WIN
    ? runSync('cscript.exe', ['//nologo', '//E:JScript', join(ROOT, 'scripts', 'paimeng-process.js'), String(pid)])
    : runSync('ps', ['-p', String(pid), '-o', 'stat=', '-o', 'lstart='], { env: { ...process.env, LC_ALL: 'C' } })
  if (!IS_WIN && result.status === 1 && !result.stdout?.trim()) return null
  if (result.status !== 0) fail(`无法查询 PID ${pid} 的启动时间。请检查 ${IS_WIN ? 'Windows Script Host' : 'ps'} 是否可用。`)
  const line = result.stdout.trim()
  if (IS_WIN) return line || null
  const space = line.indexOf(' ')
  return space > 0 && !line.startsWith('Z') ? line.slice(space).trim() : null
}

function serviceState(service) {
  const record = readState(service)
  if (!record) return { record, managed: false, unverified: false }
  const startedAt = processStartedAt(record.pid)
  return {
    record,
    managed: Boolean(startedAt && startedAt === record.startedAt),
    unverified: Boolean(startedAt && !record.startedAt),
  }
}

let lifecycleLock = null

function releaseLifecycleLock() {
  if (!lifecycleLock) return
  try {
    lifecycleLock.release()
  } finally {
    lifecycleLock = null
  }
}

for (const [signal, code] of [['SIGINT', 130], ['SIGTERM', 143], ['SIGHUP', 129]]) {
  process.once(signal, () => {
    try {
      releaseLifecycleLock()
    } finally {
      process.exit(code)
    }
  })
}

async function withLifecycleLock(action) {
  ensureLogDir()
  lifecycleLock = acquireLifecycleLock({
    lockFile: LOCK_FILE,
    pid: process.pid,
    startedAt: processStartedAt(process.pid),
    processStartedAt,
  })
  try {
    return await action()
  } finally {
    releaseLifecycleLock()
  }
}

function connectOnce(port, host, timeout) {
  return new Promise(done => {
    const socket = net.connect({ port, host })
    const finish = result => {
      socket.destroy()
      done(result)
    }
    socket.setTimeout(timeout)
    socket.once('connect', () => finish(true))
    socket.once('timeout', () => finish(false))
    socket.once('error', () => finish(false))
  })
}

// Vite 可能只监听 ::1，Tomcat 监听 ::，因此两个地址都试一次。
async function portOpen(port, timeout = 800) {
  if (await connectOnce(port, '127.0.0.1', timeout)) return true
  return connectOnce(port, '::1', timeout)
}

async function isHealthy(service) {
  try {
    const response = await fetch(SERVICES[service].health, { redirect: 'manual', signal: AbortSignal.timeout(2500) })
    await response.body?.cancel()
    return response.ok
  } catch {
    return false
  }
}

function findPidOnPort(port) {
  if (IS_WIN) {
    const result = spawnSync('netstat', ['-ano'], { encoding: 'utf8' })
    if (result.status !== 0) return null
    const line = result.stdout
      .split(/\r?\n/)
      .find(item => {
        const [protocol, localAddress, , state] = item.trim().split(/\s+/)
        return protocol === 'TCP' && localAddress.endsWith(`:${port}`) && state === 'LISTENING'
      })
    const parts = line?.trim().split(/\s+/)
    const pid = Number.parseInt(parts?.at(-1) ?? '', 10)
    return Number.isInteger(pid) ? pid : null
  }
  const result = runSync('lsof', ['-ti', `tcp:${port}`, '-sTCP:LISTEN'])
  const pid = Number.parseInt((result.stdout || '').trim(), 10)
  return Number.isInteger(pid) ? pid : null
}

// 中文按两列宽计算，保证 status 表格在终端里对齐。
function isWide(codePoint) {
  return (codePoint >= 0x1100 && codePoint <= 0x115f) ||
    (codePoint >= 0x2e80 && codePoint <= 0xa4cf) ||
    (codePoint >= 0xac00 && codePoint <= 0xd7a3) ||
    (codePoint >= 0xf900 && codePoint <= 0xfaff) ||
    (codePoint >= 0xfe30 && codePoint <= 0xfe6f) ||
    (codePoint >= 0xff00 && codePoint <= 0xff60) ||
    (codePoint >= 0xffe0 && codePoint <= 0xffe6)
}

function displayWidth(text) {
  let width = 0
  for (const char of text) width += isWide(char.codePointAt(0)) ? 2 : 1
  return width
}

function padDisplay(text, width) {
  return text + ' '.repeat(Math.max(0, width - displayWidth(text)))
}

function tailFile(file, lines) {
  const content = readFileSync(file, 'utf8').split(/\r?\n/)
  if (content.at(-1) === '') content.pop()
  return content.slice(-lines).join('\n')
}

function rotateLog(file) {
  if (!existsSync(file)) return
  if (statSync(file).size <= 10 * 1024 * 1024) return
  rmSync(`${file}.1`, { force: true })
  renameSync(file, `${file}.1`)
}

// ---------- 依赖与构建 ----------

function runSync(command, args, options = {}) {
  return spawnSync(command, args, { encoding: 'utf8', windowsHide: true, ...options })
}

function gitBash() {
  const gitPath = runSync('git', ['--exec-path']).stdout?.trim()
  const bash = gitPath && resolve(gitPath, '..', '..', '..', 'bin', 'bash.exe')
  if (!bash || !existsSync(bash)) fail('未找到 Git Bash。请确认 Git for Windows 已安装并且 git 在 PATH 中。')
  return bash
}

function parseJavaMajor(versionText) {
  const match = versionText.match(/version "(\d+)(?:\.(\d+))?/)
  if (!match) return null
  const major = Number.parseInt(match[1], 10)
  return major === 1 ? Number.parseInt(match[2], 10) : major
}

function findJavaHome() {
  const candidates = []
  if (process.env.PAIMENG_JAVA_HOME) candidates.push(process.env.PAIMENG_JAVA_HOME)
  if (process.env.JAVA_HOME) candidates.push(process.env.JAVA_HOME)

  // 以 PATH 上的 java 反推 JDK 根目录，兼容 JAVA_HOME 指向旧版本的情况。
  const which = IS_WIN ? runSync('where', ['java']) : runSync('which', ['java'])
  const javaPath = (which.stdout || '').split(/\r?\n/).find(Boolean)
  if (javaPath) {
    const home = runSync(javaPath, ['-XshowSettings:properties', '-version'])
    const match = `${home.stdout}\n${home.stderr}`.match(/java\.home = (.+)/)
    if (match) candidates.push(match[1].trim())
  }

  for (const home of candidates) {
    const javaBin = join(home, 'bin', IS_WIN ? 'java.exe' : 'java')
    if (!existsSync(javaBin)) continue
    const version = runSync(javaBin, ['-version'])
    const major = parseJavaMajor(`${version.stdout}\n${version.stderr}`)
    if (major && major >= 21) return { home, javaBin, major }
  }
  return null
}

function newestMtime(directory) {
  let newest = 0
  if (!existsSync(directory)) return newest
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    const path = join(directory, entry.name)
    if (entry.isDirectory()) newest = Math.max(newest, newestMtime(path))
    else newest = Math.max(newest, statSync(path).mtimeMs)
  }
  return newest
}

function findJar() {
  const target = join(ROOT, 'paimeng-backend', 'target')
  if (!existsSync(target)) return null
  const jars = readdirSync(target)
    .filter(name => name.endsWith('.jar') && !name.endsWith('.original') && !name.includes('-sources'))
    .map(name => ({ name, path: join(target, name), mtime: statSync(join(target, name)).mtimeMs }))
    .sort((a, b) => b.mtime - a.mtime)
  return jars[0] || null
}

function backendNeedsBuild() {
  const jar = findJar()
  if (!jar) return true
  const sources = Math.max(
    newestMtime(join(ROOT, 'paimeng-backend', 'src', 'main')),
    statSync(join(ROOT, 'paimeng-backend', 'pom.xml')).mtimeMs,
  )
  return sources > jar.mtime
}

function buildBackend({ force = false } = {}) {
  if (!force && !backendNeedsBuild()) {
    console.log(`${ok('✓')} Java 产物已是最新，跳过打包`)
    return findJar()
  }
  const java = findJavaHome()
  if (!java) fail('未找到 JDK 21+。请安装 JDK 21，或设置 PAIMENG_JAVA_HOME 指向 JDK 21 目录。')
  console.log(`→ 正在打包 Java 后端（JDK ${java.major}）…`)
  const result = runSync(IS_WIN ? gitBash() : 'sh', ['./mvnw', '-q', '-DskipTests', 'package'], {
    cwd: join(ROOT, 'paimeng-backend'),
    env: { ...process.env, JAVA_HOME: java.home },
    stdio: 'inherit',
  })
  if (result.status !== 0) fail('Java 后端打包失败，请查看上方 Maven 输出。')
  const jar = findJar()
  if (!jar) fail('打包完成但未找到 jar 产物。')
  console.log(`${ok('✓')} Java 后端打包完成：${jar.name}`)
  return jar
}

function ensurePythonDeps() {
  const venv = join(ROOT, 'paimeng-agent-service', '.venv')
  if (existsSync(venv)) return
  console.log('→ 首次运行，正在安装 Python 依赖（uv sync）…')
  const result = spawnSync('uv', ['sync', '--locked'], {
    cwd: join(ROOT, 'paimeng-agent-service'),
    env: { ...process.env, UV_PROJECT_ENVIRONMENT: '.venv' },
    stdio: 'inherit',
  })
  if (result.error?.code === 'ENOENT') fail('找不到 uv，请先安装 uv（https://docs.astral.sh/uv/）。')
  if (result.status !== 0) fail('Python 依赖安装失败。')
}

function ensureNodeModules() {
  if (existsSync(join(ROOT, 'paimeng-frontend', 'node_modules', 'vite', 'bin', 'vite.js'))) return
  console.log('→ 首次运行，正在安装前端依赖（npm ci）…')
  const bash = IS_WIN ? gitBash() : null
  const result = runSync(bash || 'npm', bash ? ['-c', 'exec npm ci'] : ['ci'], {
    cwd: join(ROOT, 'paimeng-frontend'),
    env: bash ? { ...process.env, npm_config_script_shell: bash } : process.env,
    stdio: 'inherit',
  })
  if (result.status !== 0) fail('前端依赖安装失败。')
}

// Windows 通过 Linux Docker 运行后端和 Agent。
function usesDocker(service) {
  return IS_WIN && service !== 'frontend'
}

function composeArgs(args) {
  return ['compose', '-p', COMPOSE_PROJECT, '-f', COMPOSE_FILE, ...args]
}

function compose(args, { quiet = false, jar } = {}) {
  const env = { ...process.env, PAIMENG_DOCKER_STAGING_HOST: join(ROOT, 'tmp', 'code_staging').replaceAll('\\', '/') }
  if (jar) env.PAIMENG_LOCAL_JAR = jar.path
  const result = runSync('docker', composeArgs(args), {
    env,
    stdio: quiet ? ['ignore', 'pipe', 'pipe'] : 'inherit',
  })
  if (result.status !== 0) {
    const detail = result.stderr?.trim()
    fail(`Docker Compose ${args[0]} 执行失败。请确认 Docker Desktop 已启动并使用 Linux 引擎。${detail ? '\n' + detail : ''}`)
  }
  return result.stdout
}

function containerState(service) {
  const output = compose(['ps', '--all', '--format', 'json', service], { quiet: true }).trim()
  return output ? JSON.parse(output.split(/\r?\n/)[0]) : null
}

function ensureNpmImage() {
  const builder = readFileSync(join(ROOT, SERVICES.agent.dir, 'app', 'builder', 'npm_builder.py'), 'utf8')
  const image = builder.match(/^NODE_IMAGE = "([^"]+)"$/m)?.[1]
  if (!image) fail('无法读取 Vue 构建所需的固定 Node 镜像。')
  if (runSync('docker', ['image', 'inspect', image], { stdio: 'ignore' }).status === 0) return
  if (runSync('docker', ['pull', image], { stdio: 'inherit' }).status !== 0) fail('无法预拉取 Vue 构建镜像。')
}

async function startContainer(service, options) {
  const spec = SERVICES[service]
  let state = containerState(service)
  if (state?.State === 'running') {
    if (options.build && service === 'backend') fail('Java 容器正在运行。请使用 restart backend --build 应用重新打包的产物。')
    if (await isHealthy(service)) {
      console.log(`${ok('✓')} ${spec.label} 容器已就绪`)
      return true
    }
    console.error(bad(`${spec.label} 容器仍在运行，但健康检查失败。请运行 paimeng logs ${service}。`))
    return false
  }
  if (await portOpen(spec.port)) {
    fail(`${spec.label} 端口 ${spec.port} 已被占用。若仍在运行旧版项目，请先运行 paimeng stop ${service}。`)
  }
  const jar = service === 'backend' ? buildBackend({ force: options.build }) : undefined
  if (service === 'backend') compose(['build', 'backend'])
  if (service === 'agent') {
    ensureNpmImage()
    compose(['build', 'agent'])
  }
  compose(['up', '-d', '--no-deps', '--force-recreate', service], { jar })
  const deadline = Date.now() + 120000
  while (Date.now() < deadline) {
    state = containerState(service)
    if (state?.State !== 'running') break
    if (await isHealthy(service)) {
      console.log(`${ok('✓')} ${spec.label} 就绪：${spec.health}`)
      return true
    }
    await sleep(1000)
  }
  console.error(bad(`${spec.label} 容器启动失败。请运行 paimeng logs ${service}。`))
  return false
}

async function stopContainer(service) {
  compose(['stop', service])
  if (await portOpen(SERVICES[service].port)) {
    console.error(bad(`${SERVICES[service].label} 的端口仍在监听。请核对残留进程。`))
    return false
  }
  console.log(`${ok('✓')} ${SERVICES[service].label} 容器已停止`)
  return true
}

// ---------- 进程管理 ----------

async function spawnDetached(service, command) {
  rotateLog(SERVICES[service].logFile)
  const logFd = openSync(SERVICES[service].logFile, 'a')
  let child
  try {
    writeFileSync(logFd, `\n===== ${new Date().toISOString()} 启动 ${SERVICES[service].label} =====\n`)
    child = spawn(command.cmd, command.args, {
      cwd: command.cwd,
      env: { ...process.env, ...command.env },
      detached: true,
      stdio: ['ignore', logFd, logFd],
      windowsHide: true,
    })
  } finally {
    closeSync(logFd)
  }
  await once(child, 'spawn')
  child.unref()
  try {
    const startedAt = processStartedAt(child.pid)
    if (!startedAt) fail(`${SERVICES[service].label} 在启动时退出，请查看日志：${SERVICES[service].logFile}`)
    const file = SERVICES[service].pidFile
    writeFileSync(`${file}.new`, JSON.stringify({ pid: child.pid, startedAt }))
    renameSync(`${file}.new`, file)
  } catch (error) {
    if (child.exitCode === null && child.signalCode === null) killTree(child.pid)
    throw error
  }
  return child.pid
}

function killTree(pid) {
  if (IS_WIN) {
    runSync('taskkill.exe', ['/PID', String(pid), '/T', '/F'], { stdio: 'ignore' })
  } else {
    try {
      process.kill(-pid, 'SIGTERM')
    } catch (error) {
      if (error.code !== 'ESRCH') throw error
    }
  }
}

async function waitStopped(service, record, timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (processStartedAt(record.pid) !== record.startedAt && !(await portOpen(SERVICES[service].port))) return true
    await sleep(300)
  }
  return false
}

function serviceCommand(service) {
  const cwd = join(ROOT, SERVICES[service].dir)
  if (service === 'backend') {
    const java = findJavaHome()
    if (!java) fail('未找到 JDK 21+，无法启动 Java 后端。')
    const jar = findJar()
    if (!jar) fail('未找到 Java 产物，请先运行 paimeng build。')
    return { cmd: java.javaBin, args: ['-jar', jar.path], cwd, env: { JAVA_HOME: java.home } }
  }
  if (service === 'agent') {
    return {
      cmd: 'uv',
      args: ['run', '--locked', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', String(SERVICES.agent.port)],
      cwd,
      env: { UV_PROJECT_ENVIRONMENT: '.venv' },
    }
  }
  return {
    cmd: process.execPath,
    args: [join(cwd, 'node_modules', 'vite', 'bin', 'vite.js'), '--port', String(SERVICES.frontend.port), '--strictPort'],
    cwd,
  }
}

async function waitHealthy(service, pid, timeoutMs = 120000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (!isAlive(pid)) return false
    if (await isHealthy(service)) return serviceState(service).managed
    await sleep(1000)
  }
  return false
}

async function startService(service, options = {}) {
  if (usesDocker(service)) return startContainer(service, options)
  const spec = SERVICES[service]
  const { record, managed, unverified } = serviceState(service)
  if (managed) {
    if (await isHealthy(service)) {
      console.log(`${ok('✓')} ${spec.label} 已就绪（PID ${record.pid}）`)
      return true
    }
    console.error(bad(`${spec.label} 的进程仍在运行，但健康检查失败。请查看日志：${spec.logFile}`))
    return false
  }
  if (unverified) fail(`${spec.label} 留有旧的 PID 记录（${record.pid}）。请核实此前启动的进程并停止它，再运行 start。`)
  if (await portOpen(spec.port)) {
    const occupant = findPidOnPort(spec.port)
    fail(`${spec.label} 的端口 ${spec.port} 已被 PID ${occupant ?? '未知'} 占用。请确认监听进程的归属后再处理。`)
  }

  if (service === 'backend') buildBackend({ force: options.build })
  if (service === 'agent') ensurePythonDeps()
  if (service === 'frontend') ensureNodeModules()

  const childPid = await spawnDetached(service, serviceCommand(service))
  console.log(`→ 已启动 ${spec.label}（PID ${childPid}），等待健康检查…`)
  const healthy = await waitHealthy(service, childPid)
  if (!healthy) {
    const stillAlive = serviceState(service).managed
    console.error(bad(`✗ ${spec.label} 启动失败${stillAlive ? '（进程存活但健康检查未通过）' : '（进程已退出）'}。`))
    console.error(dim(`  日志：${spec.logFile}`))
    return false
  }
  console.log(`${ok('✓')} ${spec.label} 就绪：${spec.health}`)
  return true
}

async function stopService(service) {
  const spec = SERVICES[service]
  const { record, managed, unverified } = serviceState(service)
  if (usesDocker(service) && !managed && containerState(service)) return stopContainer(service)
  if (!managed) {
    if (unverified || await portOpen(spec.port)) {
      const occupant = findPidOnPort(spec.port)
      console.error(warn(`⚠ 无法确认 ${spec.label} 的进程归属（记录 PID ${record?.pid ?? '-'}，端口 ${spec.port} 监听 PID ${occupant ?? '-'}）。请核实后再处理。`))
      return false
    }
    if (record) rmSync(spec.pidFile)
    console.log(dim(`- ${spec.label} 未运行`))
    return true
  }
  console.log(`→ 正在停止 ${spec.label}（PID ${record.pid}）…`)
  killTree(record.pid)
  if (!(await waitStopped(service, record))) {
    console.error(bad(`✗ ${spec.label} 的进程或端口 ${spec.port} 仍然存在，请检查残留进程。`))
    return false
  }
  rmSync(spec.pidFile)
  console.log(`${ok('✓')} ${spec.label} 已停止`)
  return true
}

// ---------- 中间件 ----------

function middlewareCompose() {
  if (process.env.PAIMENG_MIDDLEWARE_COMPOSE) return process.env.PAIMENG_MIDDLEWARE_COMPOSE
  const candidates = [
    join(homedir(), 'windocker_middleware', 'compose.yml'),
    join(homedir(), 'windocker_middleware', 'compose.yaml'),
  ]
  return candidates.find(existsSync) || join(ROOT, 'sql', 'pg', 'compose.dev.yml')
}

function dockerAvailable() {
  return spawnSync('docker', ['info'], { stdio: 'ignore' }).status === 0
}

async function middlewareReady(item) {
  if (!(await portOpen(item.port))) return false
  if (!item.health) return true
  try {
    const response = await fetch(item.health, { signal: AbortSignal.timeout(2000) })
    return response.ok
  } catch {
    return false
  }
}

async function ensureMiddleware() {
  const missingRequired = []
  const missingOptional = []
  for (const item of MIDDLEWARE) {
    if (await middlewareReady(item)) continue
    ;(item.required ? missingRequired : missingOptional).push(item)
  }
  if (!missingRequired.length && !missingOptional.length) {
    console.log(`${ok('✓')} 中间件就绪（PostgreSQL/Redis/SearXNG/Nginx）`)
    return
  }
  if (missingOptional.length) {
    console.log(warn(`⚠ 可选中间件未就绪：${missingOptional.map(item => item.name).join('、')}（相关功能可能不可用）`))
  }
  if (!missingRequired.length) return
  if (!dockerAvailable()) {
    fail(`中间件未就绪（${missingRequired.map(item => item.name).join('、')}），且 Docker 不可用。请先启动 Docker Desktop。`)
  }
  const compose = middlewareCompose()
  if (!existsSync(compose)) fail(`找不到中间件编排文件：${compose}。请检查 PAIMENG_MIDDLEWARE_COMPOSE。`)
  const services = missingRequired.map(item => item.service)
  console.log(`→ 正在启动中间件：${services.join('、')}`)
  const result = spawnSync('docker', ['compose', '-f', compose, 'up', '-d', ...services], { stdio: 'inherit' })
  if (result.status !== 0) fail('中间件启动失败，请查看上方 docker compose 输出。')
  for (const item of missingRequired) {
    const deadline = Date.now() + 60000
    while (Date.now() < deadline && !(await middlewareReady(item))) await sleep(1000)
    if (!(await middlewareReady(item))) fail(`中间件 ${item.name} 在 60 秒内未就绪。`)
  }
  console.log(`${ok('✓')} 中间件就绪`)
}

// ---------- 命令 ----------

function resolveServices(names) {
  if (!names.length) return [...SERVICE_ORDER]
  const requested = names.map(name => {
    const key = name.toLowerCase()
    if (!Object.hasOwn(ALIASES, key)) fail(`未知服务「${name}」。可选：backend/java、agent/python、frontend/web。`)
    return ALIASES[key]
  })
  return SERVICE_ORDER.filter(service => requested.includes(service))
}

function parseFlags(args, options = {}, allowPositionals = true) {
  return parseArgs({ args, options, allowPositionals })
}

const START_OPTIONS = {
  build: { type: 'boolean' },
  'no-middleware': { type: 'boolean' },
}

async function cmdStart(services, options) {
  if (!options['no-middleware'] && services.some(service => service !== 'frontend')) await ensureMiddleware()
  let success = true
  for (const service of services) {
    if (!(await startService(service, options))) success = false
  }
  if (!success) process.exitCode = 1
  else if (services.length === SERVICE_ORDER.length) {
    console.log(`\n${ok('项目已启动')}  前端 http://localhost:5173  ·  API http://localhost:8123/api  ·  Agent http://127.0.0.1:8000`)
  } else {
    console.log(`\n${ok('已启动')}：${services.map(service => SERVICES[service].label).join('、')}`)
  }
}

async function cmdStop(services) {
  let success = true
  for (const service of [...services].reverse()) {
    if (!(await stopService(service))) success = false
  }
  return success
}

async function cmdStatus(services) {
  const rows = []
  let healthy = 0
  for (const service of services) {
    const spec = SERVICES[service]
    const { record, managed, unverified } = serviceState(service)
    const container = usesDocker(service) ? containerState(service) : null
    const running = usesDocker(service) ? container?.State === 'running' : managed
    const port = await portOpen(spec.port)
    const health = running && port && await isHealthy(service)
    if (health) healthy += 1
    const state = running ? '运行' : managed ? '待切换' : port || unverified ? '未托管' : '未运行'
    rows.push({
      name: spec.label,
      port: String(spec.port),
      id: running && container ? container.ID.slice(0, 12) : managed ? String(record.pid) : '-',
      process: (running ? ok : bad)(padDisplay(state, 10)),
      health: health ? ok('正常') : port && !managed && !container ? warn('端口被占用，归属未确认') : bad('不可用'),
    })
  }
  const width = Math.max(...rows.map(row => displayWidth(row.name))) + 2
  console.log(`${padDisplay('服务', width)}${padDisplay('端口', 8)}${padDisplay('PID / 容器', 16)}${padDisplay('状态', 10)}健康`)
  for (const row of rows) {
    console.log(`${padDisplay(row.name, width)}${padDisplay(row.port, 8)}${padDisplay(row.id, 16)}${row.process}${row.health}`)
  }
  if (healthy !== services.length) process.exitCode = 1
}

async function cmdLogs(argv) {
  const { values, positionals } = parseFlags(argv, {
    follow: { type: 'boolean', short: 'f' },
    lines: { type: 'string', short: 'n', default: '50' },
  })
  if (positionals.length !== 1) fail('请指定一个服务，例如 paimeng logs agent。')
  const [service] = resolveServices(positionals)
  const lines = Number(values.lines)
  if (!/^\d+$/.test(values.lines) || !Number.isSafeInteger(lines) || lines <= 0) fail('日志行数必须是正整数。')
  if (usesDocker(service) && containerState(service)) {
    if (!values.follow) return compose(['logs', '--tail', String(lines), service])
    const child = spawn('docker', composeArgs(['logs', '--tail', String(lines), '--follow', service]), { stdio: 'inherit' })
    const [code] = await once(child, 'exit')
    if (code) process.exitCode = code
    return
  }
  const file = SERVICES[service].logFile
  if (!existsSync(file)) fail(`日志不存在：${file}`)
  console.log(dim(`--- ${file}（最近 ${lines} 行）---`))
  console.log(tailFile(file, lines))
  if (!values.follow) return

  let offset = statSync(file).size
  console.log(dim('--- 持续跟踪中，按 Ctrl+C 退出 ---'))
  watchFile(file, { interval: 500 }, () => {
    const size = statSync(file).size
    if (size < offset) offset = 0
    if (size === offset) return
    const fd = openSync(file, 'r')
    const buffer = Buffer.alloc(size - offset)
    readSync(fd, buffer, 0, buffer.length, offset)
    closeSync(fd)
    offset = size
    process.stdout.write(buffer)
  })
}

function cmdBuild(argv) {
  const { values } = parseFlags(argv, { deps: { type: 'boolean' } }, false)
  buildBackend({ force: true })
  if (values.deps) {
    if (usesDocker('agent')) {
      ensureNpmImage()
      compose(['build', 'agent'])
    } else ensurePythonDeps()
    ensureNodeModules()
  }
}

async function cmdDoctor() {
  const checks = []
  const record = (name, pass, detail) => checks.push({ name, pass, detail })

  const [nodeMajor, nodeMinor] = process.versions.node.split('.').map(Number)
  const nodeSupported = (nodeMajor === 20 && nodeMinor >= 19) || (nodeMajor === 22 && nodeMinor >= 12) || nodeMajor > 22
  record('Node.js', nodeSupported, `v${process.versions.node}（需要 20.x ≥ 20.19 或 22.12+）`)

  const java = findJavaHome()
  record('JDK 21+', Boolean(java), java ? java.home : '未找到，设置 PAIMENG_JAVA_HOME')

  if (IS_WIN) {
    const engine = runSync('docker', ['info', '--format', '{{.OSType}}'])
    record('Docker Linux 引擎', engine.stdout?.trim() === 'linux', engine.stdout?.trim() || '未运行')
    const config = runSync('docker', composeArgs(['config', '--quiet']))
    record('本地 Docker 编排', config.status === 0, config.status === 0 ? '配置有效' : '配置不可用')
  } else {
    const uv = spawnSync('uv', ['--version'], { encoding: 'utf8' })
    record('uv', uv.status === 0, uv.status === 0 ? uv.stdout.trim() : '未安装')
  }

  const docker = dockerAvailable()
  record('Docker', docker, docker ? '可用' : '未运行 Docker Desktop')

  for (const file of ['paimeng-backend/src/main/resources/application-local.yml', 'paimeng-agent-service/.env']) {
    const exists = existsSync(join(ROOT, file))
    record(file, exists, exists ? '存在' : '缺失（从主检出复制）')
  }

  for (const item of MIDDLEWARE) {
    const ready = await middlewareReady(item)
    record(`中间件 ${item.name}`, ready, ready ? `端口 ${item.port} 就绪` : `端口 ${item.port} 未就绪`)
  }

  const gateway = await fetch('http://127.0.0.1:3425/v1/models', { signal: AbortSignal.timeout(2000) })
    .then(response => response.ok)
    .catch(() => false)
  record('模型网关 3425', gateway, gateway ? '可用' : '未运行（生成链路不可用，不影响页面启动）')

  const width = Math.max(...checks.map(check => [...check.name].length)) + 2
  for (const check of checks) {
    console.log(`${check.pass ? ok('✓') : bad('✗')} ${check.name}${' '.repeat(Math.max(0, width - [...check.name].length))}${dim(check.detail)}`)
  }
  const failed = checks.filter(check => !check.pass)
  if (failed.length) {
    console.error(`\n${bad(`${failed.length} 项检查未通过`)}`)
    process.exitCode = 1
  } else {
    console.log(`\n${ok('全部检查通过')}`)
  }
}

function usage() {
  console.log(`用法：paimeng <命令> [服务...] [选项]

命令：
  start [backend|agent|frontend...]   启动项目（默认全部），检查所需中间件并按需打包
  stop  [backend|agent|frontend...]   停止项目服务，保留共享中间件和数据卷
  restart [backend|agent|frontend...] 重启项目
  status [backend|agent|frontend...]  查看指定服务的健康状态，默认检查全部
  logs <服务> [-f] [-n 行数]          查看日志，-f 持续跟踪
  build [--deps]                      强制重新打包 Java，--deps 同时补装缺失依赖
  doctor                              检查本机前置条件
  help                                显示本帮助

start 和 restart 支持 --build 在启动 Java 服务前强制打包，以及 --no-middleware 跳过中间件检查。
Windows 使用 Docker Desktop 的 Linux 引擎运行 Java 和 Python Agent。
状态命令在所选服务全部由本 CLI 管理且健康时返回 0。

示例：
  ./scripts/paimeng start
  ./scripts/paimeng restart backend
  ./scripts/paimeng logs agent -f
`)
}

async function main() {
  const [command, ...rest] = process.argv.slice(2)
  if (rest.includes('--help') || rest.includes('-h')) return usage()
  switch (command) {
    case 'start':
    case 'restart': {
      const { values, positionals } = parseFlags(rest, START_OPTIONS)
      const services = resolveServices(positionals)
      return withLifecycleLock(async () => {
        if (command === 'restart' && !(await cmdStop(services))) fail('停止阶段未完成，重启已取消。')
        await cmdStart(services, values)
      })
    }
    case 'stop': {
      const services = resolveServices(parseFlags(rest).positionals)
      return withLifecycleLock(async () => {
        if (!(await cmdStop(services))) process.exitCode = 1
      })
    }
    case 'status':
      return cmdStatus(resolveServices(parseFlags(rest).positionals))
    case 'logs':
      return cmdLogs(rest)
    case 'build':
      return withLifecycleLock(() => cmdBuild(rest))
    case 'doctor':
      return cmdDoctor()
    case 'help':
    case '--help':
    case '-h':
    case undefined:
      return usage()
    default:
      fail(`未知命令「${command}」。运行 paimeng help 查看用法。`)
  }
}

main().catch(error => {
  console.error(bad(`执行失败：${error.message}`))
  process.exitCode = 1
})
