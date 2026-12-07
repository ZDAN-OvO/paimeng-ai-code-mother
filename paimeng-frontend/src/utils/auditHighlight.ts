import hljs from 'highlight.js'

type AuditToken = { text: string; className?: string }

const entities: Record<string, string> = {
  '&lt;': '<',
  '&gt;': '>',
  '&amp;': '&',
  '&quot;': '"',
  '&#x27;': "'",
  '&#39;': "'",
  '&apos;': "'",
}

export function parseHighlightedText(markup: string, source: string): AuditToken[] {
  const fallback = [{ text: source }]
  const classes: string[] = []
  const tokens: AuditToken[] = []
  for (const part of markup.match(/<[^>]*>|[^<]+|</g) ?? []) {
    if (part === '</span>') {
      if (!classes.pop()) return fallback
    } else if (part.startsWith('<')) {
      const match = /^<span class="([A-Za-z0-9_-]+(?: [A-Za-z0-9_-]+)*)">$/.exec(part)
      if (!match) return fallback
      const className = match[1]!
      const supported =
        className.split(' ').some((name) => /^hljs-[\w-]+$/.test(name)) ||
        /^language-[\w-]+$/.test(className)
      if (!supported) return fallback
      classes.push(className)
    } else {
      const text = part.replace(
        /&(?:lt|gt|amp|quot|apos|#x27|#39);/g,
        (entity) => entities[entity]!,
      )
      tokens.push({ text, className: classes.join(' ') || undefined })
    }
  }
  return !classes.length && tokens.map((token) => token.text).join('') === source
    ? tokens
    : fallback
}

const languages: Record<string, string> = {
  vue: 'xml',
  html: 'xml',
  htm: 'xml',
  svg: 'xml',
  jsx: 'javascript',
  tsx: 'typescript',
  mjs: 'javascript',
  cjs: 'javascript',
  mts: 'typescript',
  cts: 'typescript',
  mdx: 'markdown',
  jsonc: 'json',
}

// 结构化内容在解析后处理控制字符，保留源码里的字面转义。
function normalizeJsonString(text: string) {
  return text
    .replace(/(?:\x1b\[|\x9b)[0-?]*[ -/]*[@-~]/g, '')
    .replace(/[\x00-\x08\x0b-\x1f\x7f-\x9f]/g, (char) => {
      const code = char.charCodeAt(0)
      if (code === 127) return '␡'
      return code < 32 ? String.fromCharCode(0x2400 + code) : '�'
    })
}

export function formatAuditText(
  source: string,
  format: 'code' | 'json' | 'text',
  filePath?: string | null,
) {
  let text = source
  let language: string | undefined
  if (format === 'json') {
    try {
      const parsed: unknown = JSON.parse(source, (_key, value: unknown) => {
        if (typeof value === 'string') return normalizeJsonString(value)
        if (value && typeof value === 'object' && !Array.isArray(value)) {
          return Object.fromEntries(
            Object.entries(value).map(([key, child]) => [normalizeJsonString(key), child]),
          )
        }
        return value
      })
      text = JSON.stringify(parsed, null, 2)
      language = 'json'
    } catch {
      // 截断或旧格式保留原文。
    }
  } else if (format === 'code') {
    const extension = /\.([A-Za-z\d]+)$/.exec(filePath ?? '')?.[1]?.toLowerCase()
    if (extension) {
      language = Object.prototype.hasOwnProperty.call(languages, extension)
        ? languages[extension]
        : extension
    }
  }
  if (language && hljs.getLanguage(language) && text) {
    try {
      const markup = hljs.highlight(text, { language, ignoreIllegals: true }).value
      return { text, tokens: parseHighlightedText(markup, text) }
    } catch {
      // 高亮失败时仍可阅读和复制原文。
    }
  }
  return { text, tokens: [{ text }] as AuditToken[] }
}

export function copyAuditText(text: string) {
  return navigator.clipboard.writeText(text)
}
