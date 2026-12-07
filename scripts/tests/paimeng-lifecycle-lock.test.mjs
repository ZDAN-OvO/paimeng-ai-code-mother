import assert from 'node:assert/strict'
import { once } from 'node:events'
import { pathToFileURL } from 'node:url'
import { spawn } from 'node:child_process'
import { closeSync, mkdtempSync, readFileSync, writeSync } from 'node:fs'
import net from 'node:net'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import test from 'node:test'

import { acquireLifecycleLock, lifecycleLockPort, lifecycleLockAddress } from '../paimeng-lifecycle-lock.mjs'
import { openServiceLog } from '../paimeng-service-log.mjs'

const MODULE_URL = pathToFileURL(
  join(dirname(fileURLToPath(import.meta.url)), '..', 'paimeng-lifecycle-lock.mjs'),
).href

async function freePort() {
  const server = net.createServer()
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen({ host: '127.0.0.1', port: 0 }, resolve)
  })
  const { port } = server.address()
  await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
  return port
}

test('allows only one live owner on a lock port', async () => {
  const port = await freePort()
  const lock = await acquireLifecycleLock({ port })

  await assert.rejects(() => acquireLifecycleLock({ port }), /另一个启停或构建命令正在运行/)
  await lock.release()
})

test('two concurrent acquisitions cannot both hold the lock', async () => {
  const port = await freePort()
  const results = await Promise.allSettled([
    acquireLifecycleLock({ port }),
    acquireLifecycleLock({ port }),
  ])

  const owners = results.filter(result => result.status === 'fulfilled')
  assert.equal(owners.length, 1)
  assert.equal(results.filter(result => result.status === 'rejected').length, 1)
  await owners[0].value.release()
})

test('allows acquisition again after release and makes release idempotent', async () => {
  const port = await freePort()
  const first = await acquireLifecycleLock({ port })
  await first.release()
  await first.release()

  const second = await acquireLifecycleLock({ port })
  await second.release()
})

test('gives different checkouts different lock ports', () => {
  assert.notEqual(
    lifecycleLockPort('C:/Users/fixture/one'),
    lifecycleLockPort('C:/Users/fixture/two'),
  )
})

test('creates a missing log directory before opening the service log', () => {
  const file = join(mkdtempSync(join(tmpdir(), 'paimeng-log-')), 'nested', 'logs', 'frontend.log')
  const descriptor = openServiceLog(file)
  try {
    writeSync(descriptor, 'ready')
  } finally {
    closeSync(descriptor)
  }

  assert.equal(readFileSync(file, 'utf8'), 'ready')
})

test('the operating system releases the port after the owner process exits', { timeout: 15_000 }, async () => {
  const port = await freePort()
  const code = `
    import { acquireLifecycleLock } from ${JSON.stringify(MODULE_URL)};
    const lock = await acquireLifecycleLock({ port: ${port} });
    console.log('LOCK_READY');
    setInterval(() => {}, 1000);
  `
  const child = spawn(process.execPath, ['--input-type=module', '--eval', code], {
    stdio: ['ignore', 'pipe', 'inherit'],
  })
  try {
    let output = ''
    for await (const chunk of child.stdout) {
      output += chunk
      if (output.includes('LOCK_READY')) break
    }
    assert.match(output, /LOCK_READY/)
  } finally {
    child.kill()
    if (child.exitCode === null && child.signalCode === null) await once(child, 'exit')
  }

  const lock = await acquireLifecycleLock({ port })
  await lock.release()
})

test('Windows lifecycle locks use a deterministic pipe instead of a TCP port', () => {
  const one = lifecycleLockAddress('C:/Users/fixture/one', 'win32')
  assert.ok(one.path.startsWith('\\\\.\\pipe\\paimeng-lifecycle-'))
  assert.equal(one.port, undefined)
  assert.deepEqual(one, lifecycleLockAddress('c:/users/fixture/ONE', 'win32'))
  assert.notDeepEqual(one, lifecycleLockAddress('C:/Users/fixture/two', 'win32'))
  assert.deepEqual(lifecycleLockAddress('/fixture/one', 'linux'), {
    host: '127.0.0.1', port: lifecycleLockPort('/fixture/one'),
  })
})

if (process.platform === 'win32') {
  test('the production Windows pipe excludes another process and releases after exit', { timeout: 15_000 }, async () => {
    const address = lifecycleLockAddress('C:/fixture/pipe-lock-' + process.pid, 'win32')
    const code = `
      import { acquireLifecycleLock } from ${JSON.stringify(MODULE_URL)};
      await acquireLifecycleLock(${JSON.stringify(address)});
      console.log('LOCK_READY');
      setInterval(() => {}, 1000);
    `
    const child = spawn(process.execPath, ['--input-type=module', '--eval', code], {
      stdio: ['ignore', 'pipe', 'inherit'],
    })
    try {
      let output = ''
      for await (const chunk of child.stdout) {
        output += chunk
        if (output.includes('LOCK_READY')) break
      }
      assert.match(output, /LOCK_READY/)
      await assert.rejects(() => acquireLifecycleLock(address), /另一个启停或构建命令正在运行/)
    } finally {
      child.kill()
      if (child.exitCode === null && child.signalCode === null) await once(child, 'exit')
    }
    const lock = await acquireLifecycleLock(address)
    await lock.release()
  })
}
