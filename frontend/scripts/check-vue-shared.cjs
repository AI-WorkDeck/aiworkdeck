// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Inspect shipped JS, not node_modules or a build-time success stamp (#2924).
const fs = require('node:fs')
const path = require('node:path')
const { parse } = require('acorn')

const VERSION = '3.5.44'
const identifier = (node, name) => node?.type === 'Identifier' && node.name === name
const boolean = (node, value) => (node?.type === 'Literal' && node.value === value)
  || (node?.type === 'UnaryExpression' && node.operator === '!' && node.argument.type === 'Literal'
    && !node.argument.value === value)
function walk(node, visit) {
  if (!node || typeof node !== 'object') return
  if (node.type) visit(node)
  for (const value of Object.values(node)) {
    if (Array.isArray(value)) value.forEach(child => walk(child, visit))
    else if (value && typeof value === 'object') walk(value, visit)
  }
}
function isWritableDef(fn) {
  if (!['ArrowFunctionExpression', 'FunctionExpression', 'FunctionDeclaration'].includes(fn?.type)) return false
  const [object, key, value, writable] = fn.params
  if (fn.params.length !== 4 || ![object, key, value].every(p => p.type === 'Identifier')
    || writable.type !== 'AssignmentPattern' || writable.left.type !== 'Identifier'
    || !boolean(writable.right, false)) return false
  const body = fn.body.type === 'BlockStatement' && fn.body.body.length === 1
    ? fn.body.body[0].expression : fn.body
  if (body?.type !== 'CallExpression' || body.callee.type !== 'MemberExpression'
    || body.callee.computed || !identifier(body.callee.object, 'Object')
    || !identifier(body.callee.property, 'defineProperty') || body.arguments.length !== 3) return false
  const [target, property, descriptor] = body.arguments
  if (!identifier(target, object.name) || !identifier(property, key.name) || descriptor.type !== 'ObjectExpression') return false
  if (!descriptor.properties.every(p => p.type === 'Property' && !p.computed && p.kind === 'init')) return false
  const props = Object.fromEntries(descriptor.properties.map(p => [p.key?.name || p.key?.value, p.value]))
  return descriptor.properties.length === 4 && boolean(props.configurable, true) && boolean(props.enumerable, false)
    && identifier(props.value, value.name) && identifier(props.writable, writable.left.name)
}

function inspectVueSharedCode(code, file = '<bundle>') {
  const fail = message => { throw new Error(`[vue-shared gate] ${file}: ${message}`) }
  const comments = []
  const ast = parse(code, { ecmaVersion: 'latest', sourceType: 'module', onComment: comments })
  const versions = comments.flatMap(c => [...c.value.matchAll(/@vue\/shared v([\d.]+)/g)].map(m => m[1]))
  const runtime = comments.some(c => /@dcloudio\/uni-h5-vue v/.test(c.value))
  if (versions.some(v => v !== VERSION)) fail(`expected @vue/shared ${VERSION}; found ${versions.join(', ')}`)
  if (!runtime) return { shared: versions.length, runtimes: 0 }
  if (!versions.length) fail('uni H5 runtime has no co-located @vue/shared version; review chunk layout')
  const helpers = new Set()
  for (const statement of ast.body) {
    if (statement.type === 'VariableDeclaration') {
      for (const d of statement.declarations) if (d.id.type === 'Identifier' && isWritableDef(d.init)) helpers.add(d.id.name)
    } else if (statement.type === 'FunctionDeclaration' && isWritableDef(statement)) helpers.add(statement.id.name)
  }
  if (!helpers.size) fail('missing four-parameter shared.def with writable descriptor')
  let slots = 0
  walk(ast, node => {
    if (node.type !== 'CallExpression' || node.callee.type !== 'Identifier' || !helpers.has(node.callee.name)
      || node.arguments[1]?.type !== 'Literal' || node.arguments[1].value !== '_') return
    slots++
    if (node.arguments.length !== 4 || !boolean(node.arguments[3], true)) fail('missing #1679 slot flag fourth argument true')
  })
  if (slots !== 1) fail(`expected one #1679 slot flag call, found ${slots}; review runtime changes`)
  return { shared: versions.length, runtimes: 1 }
}

function checkVueSharedDist(dir) {
  if (!fs.existsSync(path.join(dir, 'index.html'))) throw new Error(`[vue-shared gate] missing index.html: ${dir}`)
  let shared = 0
  let runtimes = 0
  function scan(folder) {
    for (const entry of fs.readdirSync(folder, { withFileTypes: true })) {
      const file = path.join(folder, entry.name)
      if (entry.isDirectory()) scan(file)
      else if (entry.isFile() && entry.name.endsWith('.js')) {
        const code = fs.readFileSync(file, 'utf8')
        if (!code.includes('@vue/shared') && !code.includes('@dcloudio/uni-h5-vue')) continue
        const result = inspectVueSharedCode(code, file)
        shared += result.shared
        runtimes += result.runtimes
      }
    }
  }
  scan(dir)
  if (!shared || !runtimes) throw new Error(`[vue-shared gate] ${dir}: missing shared/runtime evidence; refusing unverified frontend`)
  console.log(`[vue-shared gate] PASS ${dir}: @vue/shared ${VERSION}, #1679 writable slots (${runtimes} runtime)`)
  return { shared, runtimes }
}

module.exports = { checkVueSharedDist, inspectVueSharedCode, VERSION }
if (require.main === module) {
  try { checkVueSharedDist(path.resolve(process.argv[2] || path.join(__dirname, '../dist/build/h5'))) }
  catch (error) { console.error(error.message); process.exitCode = 1 }
}
