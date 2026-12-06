import { createHash } from 'node:crypto'
import net from 'node:net'

export function lifecycleLockPort(root) {
  const digest = createHash('sha256').update(root.toLowerCase()).digest()
  return 41000 + (digest.readUInt16BE(0) % 20000)
}

export async function acquireLifecycleLock({ port, host = '127.0.0.1' }) {
  const server = net.createServer(socket => socket.destroy())
  await new Promise((resolve, reject) => {
    const onError = error => {
      server.off('listening', onListening)
      if (error.code === 'EADDRINUSE') {
        reject(new Error(`另一个启停或构建命令正在运行，或本地锁端口 ${port} 已被其他程序占用`))
        return
      }
      reject(error)
    }
    const onListening = () => {
      server.off('error', onError)
      resolve()
    }
    server.once('error', onError)
    server.once('listening', onListening)
    server.listen({ host, port, exclusive: true })
  })

  let released = false
  return {
    async release() {
      if (released) return
      released = true
      await new Promise((resolve, reject) => {
        server.close(error => error ? reject(error) : resolve())
      })
    },
  }
}
