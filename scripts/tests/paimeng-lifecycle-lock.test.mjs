import assert from 'node:assert/strict'
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'

import { acquireLifecycleLock } from '../paimeng-lifecycle-lock.mjs'

function fixture() {
  const directory = mkdtempSync(join(tmpdir(), 'paimeng-lock-'))
  return { directory, lockFile: join(directory, 'lifecycle.lock') }
}

function acquire(lockFile, processStartedAt, pid = 100) {
  return acquireLifecycleLock({
    lockFile,
    pid,
    startedAt: 'start-current',
    processStartedAt,
  })
}

test('releases the lock it owns', () => {
  const { lockFile } = fixture()
  const lock = acquire(lockFile, () => 'start-current')

  assert.equal(lock.release(), true)
  assert.equal(existsSync(lockFile), false)
})

test('rejects a lock owned by the same live process instance', () => {
  const { lockFile } = fixture()
  const live = () => 'start-current'
  acquire(lockFile, live)

  assert.throws(() => acquire(lockFile, live), /另一个启停或构建命令正在运行/)
})

test('reclaims a lock after the owning process exits or its PID is reused', () => {
  const { lockFile } = fixture()
  writeFileSync(lockFile, JSON.stringify({ pid: 100, startedAt: 'start-old', token: 'old-token' }))

  const lock = acquire(lockFile, () => null)
  assert.equal(lock.release(), true)

  writeFileSync(lockFile, JSON.stringify({ pid: 100, startedAt: 'start-old', token: 'old-token' }))
  const reused = acquire(lockFile, () => 'start-reused')
  assert.equal(reused.release(), true)
})

test('reclaims a legacy PID lock only after that PID is gone', () => {
  const { lockFile } = fixture()
  writeFileSync(lockFile, '100')
  assert.throws(() => acquire(lockFile, () => 'start-current'), /另一个启停或构建命令正在运行/)

  writeFileSync(lockFile, '100')
  const lock = acquire(lockFile, () => null)
  assert.equal(lock.release(), true)
})

test('does not remove a lock that was replaced by another process', () => {
  const { lockFile } = fixture()
  const lock = acquire(lockFile, () => 'start-current')
  const replacement = { pid: 200, startedAt: 'start-other', token: 'other-token' }
  writeFileSync(lockFile, JSON.stringify(replacement))

  assert.equal(lock.release(), false)
  assert.deepEqual(JSON.parse(readFileSync(lockFile, 'utf8')), replacement)
})
