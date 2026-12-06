import { randomUUID } from 'node:crypto'
import { closeSync, mkdirSync, openSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { dirname } from 'node:path'

function readOwner(lockFile) {
  let raw
  try {
    raw = readFileSync(lockFile, 'utf8').trim()
  } catch (error) {
    if (error.code === 'ENOENT') return { kind: 'missing' }
    throw error
  }
  try {
    const value = JSON.parse(raw)
    if (Number.isSafeInteger(value?.pid) && value.pid > 0 &&
        typeof value.startedAt === 'string' && value.startedAt &&
        typeof value.token === 'string' && value.token) {
      return { kind: 'record', record: value }
    }
  } catch {
    // 旧版锁文件只有 PID，继续按兼容格式解析。
  }
  if (/^\d+$/.test(raw)) return { kind: 'legacy', pid: Number(raw) }
  return { kind: 'invalid' }
}

function ownerDescription(owner) {
  if (owner.kind === 'record') return `PID ${owner.record.pid}`
  if (owner.kind === 'legacy') return `PID ${owner.pid}（旧版锁）`
  return '无法识别的所有者'
}

function activeOwner(owner, processStartedAt) {
  const pid = owner.kind === 'record' ? owner.record.pid : owner.pid
  const startedAt = processStartedAt(pid)
  if (!startedAt) return false
  return owner.kind === 'legacy' || startedAt === owner.record.startedAt
}

export function acquireLifecycleLock({ lockFile, pid, startedAt, processStartedAt }) {
  mkdirSync(dirname(lockFile), { recursive: true })
  for (let attempt = 0; attempt < 2; attempt += 1) {
    let descriptor
    try {
      descriptor = openSync(lockFile, 'wx')
    } catch (error) {
      if (error.code !== 'EEXIST' || attempt > 0) throw error
      const owner = readOwner(lockFile)
      if (owner.kind === 'missing') continue
      if (owner.kind === 'invalid') {
        throw new Error(`操作锁的所有者记录无效，请核对后清理：${lockFile}`)
      }
      if (activeOwner(owner, processStartedAt)) {
        throw new Error(`另一个启停或构建命令正在运行（${ownerDescription(owner)}）：${lockFile}`)
      }
      try {
        rmSync(lockFile)
      } catch (error) {
        if (error.code !== 'ENOENT') throw error
      }
      continue
    }

    const record = { pid, startedAt: startedAt || null, token: randomUUID() }
    try {
      writeFileSync(descriptor, JSON.stringify(record))
      closeSync(descriptor)
    } catch (error) {
      try {
        closeSync(descriptor)
      } catch {
        // 写入失败时按下面清理，不再掩盖原始错误。
      }
      rmSync(lockFile, { force: true })
      throw error
    }

    return {
      release() {
        const current = readOwner(lockFile)
        if (current.kind !== 'record' || current.record.token !== record.token) return false
        rmSync(lockFile)
        return true
      },
    }
  }
  throw new Error(`无法取得操作锁：${lockFile}`)
}
