import { spawnSync } from 'node:child_process'
import { lstatSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('..', import.meta.url))
const configPaths = [
  'paimeng-backend/src/main/resources/application-local.yml',
  'paimeng-agent-service/.env',
]

function run(command, args, directory, env = process.env) {
  const result = spawnSync(command, args, {
    cwd: join(root, directory),
    env,
    stdio: 'inherit',
  })
  if (result.error?.code === 'ENOENT') {
    throw new Error(`找不到 ${command}。请确认它已安装并在 Orca 的 PATH 中。`)
  }
  if (result.error) throw result.error
  if (result.status !== 0) {
    throw new Error(`${directory}：${command} ${args.join(' ')} 失败（${result.signal ?? result.status}）。`)
  }
}

try {
  const missing = configPaths.filter(path => !statSync(join(root, path), { throwIfNoEntry: false })?.isFile())
  if (missing.length) {
    throw new Error(`缺少本地配置：${missing.join('、')}。请从 Orca 注册的主检出复制到当前 worktree，再重新运行此脚本。`)
  }

  // npm ci 会重建依赖目录；遇到链接（包括 Windows 目录联接）时不能写入共享目录。
  for (const path of ['paimeng-frontend/node_modules', 'paimeng-agent-service/.venv']) {
    if (lstatSync(join(root, path), { throwIfNoEntry: false })?.isSymbolicLink()) {
      throw new Error(`依赖目录 ${path} 是链接。请关闭该目录的共享，再用独立的依赖目录安装。`)
    }
  }

  if (process.platform === 'win32') {
    // Windows 的 npm 入口是批处理文件，由 cmd.exe 执行。
    run(process.env.ComSpec ?? 'cmd.exe', ['/d', '/c', 'npm', 'ci'], 'paimeng-frontend')
  } else {
    run('npm', ['ci'], 'paimeng-frontend')
  }
  run('uv', ['sync', '--locked'], 'paimeng-agent-service', {
    ...process.env,
    UV_PROJECT_ENVIRONMENT: '.venv',
  })
  console.log('Worktree 配置已就绪，前端和 Python 依赖已安装。')
} catch (error) {
  console.error(`Worktree 初始化失败：${error.message}`)
  process.exitCode = 1
}
