import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { compileScript, parse } from '@vue/compiler-sfc'
import ts from 'typescript'
import { createRenderer } from 'vue'

const require = createRequire(import.meta.url)

export function loadAuditModule(path, imports = {}, globals = {}) {
  const modules = new Map()
  function load(modulePath) {
    if (modules.has(modulePath)) return modules.get(modulePath)
    let source = readFileSync(new URL('../../src/' + modulePath, import.meta.url), 'utf8')
    if (modulePath.endsWith('.vue')) {
      source = compileScript(parse(source).descriptor, {
        id: modulePath,
        inlineTemplate: true,
      }).content
    }
    const code = ts.transpileModule(source, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2021 },
    }).outputText
    const exports = {}
    modules.set(modulePath, exports)
    new Function('require', 'exports', ...Object.keys(globals), code)(
      (id) => {
        if (Object.hasOwn(imports, id)) return imports[id]
        if (
          id === '@/components/MarkdownRenderer.vue' ||
          id === '@/components/MessageImageGrid.vue'
        ) {
          return { default: { render: () => null } }
        }
        if (!id.startsWith('@/')) return require(id)
        return load(id.slice(2) + (id.endsWith('.vue') ? '' : '.ts'))
      },
      exports,
      ...Object.values(globals),
    )
    return exports
  }
  return load(path)
}

const node = (tag, text = '') => ({ tag, text, children: [], props: {} })

export function createAuditRenderer() {
  function remove(child) {
    if (child.parent) child.parent.children.splice(child.parent.children.indexOf(child), 1)
  }
  const root = node('root')
  const renderer = createRenderer({
    createElement: (tag) => node(tag),
    createText: (text) => node('#text', text),
    createComment: () => node('#comment'),
    insert(child, parent, anchor) {
      remove(child)
      child.parent = parent
      if (anchor) parent.children.splice(parent.children.indexOf(anchor), 0, child)
      else parent.children.push(child)
    },
    remove,
    parentNode: (child) => child.parent,
    nextSibling: (child) => child.parent.children[child.parent.children.indexOf(child) + 1],
    setElementText: (child, text) => {
      child.text = text
      child.children = []
    },
    setText: (child, text) => {
      child.text = text
    },
    patchProp: (child, key, _previous, value) => {
      child.props[key] = value
    },
  })
  function findAll(match, parent = root, visible = true) {
    return parent.children.flatMap((child) => {
      if (visible && child.props.inert) return []
      return [...(match(child) ? [child] : []), ...findAll(match, child, visible)]
    })
  }
  const byClass = (name, parent = root, visible = true) =>
    findAll((child) => child.props.class?.split(' ').includes(name), parent, visible)
  return { root, renderer, findAll, byClass }
}

export function treeText(node) {
  return node.text + node.children.map(treeText).join('')
}
