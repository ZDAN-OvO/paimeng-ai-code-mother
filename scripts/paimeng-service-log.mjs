import { existsSync, mkdirSync, openSync, renameSync, rmSync, statSync } from 'node:fs'
import { dirname } from 'node:path'

const MAX_LOG_BYTES = 10 * 1024 * 1024

function rotate(file) {
  if (!existsSync(file)) return
  if (statSync(file).size <= MAX_LOG_BYTES) return
  rmSync(`${file}.1`, { force: true })
  renameSync(file, `${file}.1`)
}

export function openServiceLog(file) {
  mkdirSync(dirname(file), { recursive: true })
  rotate(file)
  return openSync(file, 'a')
}
