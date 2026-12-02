/// <reference lib="es2022.intl" />

const graphemes =
  typeof Intl.Segmenter === 'function'
    ? new Intl.Segmenter(undefined, { granularity: 'grapheme' })
    : undefined
const visibleCharacter = /[\p{L}\p{N}\p{P}\p{S}]/u
// 保留文字和表情使用的连接符，以及黑旗表情的地区标签。
const emojiTagFlag = /\u{1F3F4}[\u{E0061}-\u{E007A}]+\u{E007F}/gu
const invalidCharacter = /[\p{Cc}\p{Cs}]|(?![\u200C\u200D])\p{Cf}/u

export const maxProfileNameLength = 20
const maxProfileNameCodePoints = 256

function segmentName(name: string) {
  const trimmed = name.trim()
  return graphemes
    ? Array.from(graphemes.segment(trimmed), ({ segment }) => segment)
    : Array.from(trimmed)
}

export function countProfileNameCharacters(name: string) {
  return segmentName(name).length
}

export function validateProfileName(name: string) {
  const trimmed = name.trim()
  if (!trimmed) return '请输入昵称'
  if (Array.from(trimmed).length > maxProfileNameCodePoints) return '昵称超出存储长度，请缩短后重试'
  if (invalidCharacter.test(trimmed.replace(emojiTagFlag, ''))) {
    return '昵称不能包含控制字符或无效字符'
  }
  if (!visibleCharacter.test(trimmed)) return '昵称至少要有 1 个可见字符'
  if (countProfileNameCharacters(trimmed) > maxProfileNameLength) return '昵称最多 20 个可见字符'
  return ''
}

export function profileAvatarCharacter(name?: string | null) {
  return segmentName(name ?? '').find((segment) => visibleCharacter.test(segment)) || 'U'
}
