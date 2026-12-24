// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Checks skills/ of a brand folder. The app reads a skill as text only and fills gaps with its own defaults
// (SkillMarkdownPackageService.java); what it would ignore or guess is an error here.
import fs from 'node:fs'
import path from 'node:path'
import { KIT_DIR, canonicalLocale, isTodo, listTokens } from './brand.mjs'

// The limits of SkillMarkdownPackageService.java.
const ID = /^(?=.{2,50}$)[a-z0-9]+(-[a-z0-9]+)*$/
const FILES = /^(SKILL\.md|[^/]+\.md|(references|checklists)\/.+\.(md|txt)|table-columns\.ya?ml|(LICENSE|NOTICE)(\.txt)?)$/
const LARGEST = { 'SKILL.md': 200, other: 100 }
const MOST = { files: 20, all: 512 }

const unquote = (v) => v.trim().replace(/^(["'])(.*)\1$/, '$2').trim()
const list = (v) => (Array.isArray(v) ? v : String(v ?? '').replace(/^\[(.*)\]$/s, '$1').split(',')).map(unquote).filter(Boolean)

/** name, version and languages of a SKILL.md header: "key: value", [a, b] or a list on several lines, also under metadata. */
export function readHeader(text) {
  const lines = text.replace(/^\ufeff/, '').replaceAll('\r\n', '\n').split('\n')
  if (!/^---[ \t]*$/.test(lines[0])) return { problem: 'does not begin with a header (a line ---, then "name: ..." and so on)' }
  const end = lines.findIndex((l, i) => i > 0 && /^(---|\.\.\.)[ \t]*$/.test(l))
  if (end < 0) return { problem: 'the header is not closed; a line --- must follow it' }
  const own = {}
  const metadata = {}
  let into = null
  for (const line of lines.slice(1, end)) {
    const item = /^\s*-\s+(.*)$/.exec(line)
    if (item && into) { into.push(item[1]); continue }
    const pair = /^( *)([\w-]+):(?:\s+(.*))?$/.exec(line)
    if (!pair) continue
    const [, indent, key, raw] = pair
    if (!indent) own.metadata = key === 'metadata'
    else if (!own.metadata) continue
    const target = indent ? metadata : own
    if (/^[^"'[{|>].*:(\s|$)/.test(raw ?? '')) return { problem: `${key} holds a colon; put the text in quotes, or the app cannot read the header` }
    const value = (raw ?? '').replace(/\s+#.*$/, '')
    into = value ? null : []
    if (key !== 'metadata') target[key] = value ? unquote(value) : into
  }
  return {
    name: own.name, description: own.description,
    version: own.version ?? metadata.version,
    languages: list(own.languages).length ? list(own.languages) : list(metadata.language),
    body: lines.slice(end + 1).join('\n').trim(),
  }
}

/** Ids of the skills that come with the app: backend/skills and the built-in plugins. The website and mobile repos have neither. */
function productSkills(repo) {
  const folders = (rel) => (fs.existsSync(path.join(repo, rel)) ? fs.readdirSync(path.join(repo, rel)).map((name) => path.join(repo, rel, name)) : [])
  const manifest = (dir) => (fs.existsSync(path.join(dir, 'manifest.json')) ? JSON.parse(fs.readFileSync(path.join(dir, 'manifest.json'), 'utf8')) : {})
  const skills = [...folders('backend/skills'), ...folders('official-plugins').flatMap((dir) => (manifest(dir).skills || []).map((s) => path.join(dir, s)))]
  return new Set(skills.filter((dir) => fs.existsSync(path.join(dir, 'skill.yml'))).map((dir) => /^id:\s*["']?([\w-]+)/m.exec(fs.readFileSync(path.join(dir, 'skill.yml'), 'utf8'))?.[1]))
}

/** Returns { errors: [text], todos: [text] }. */
export function checkSkills(dir) {
  const root = path.join(dir, 'skills')
  const errors = []
  const todos = []
  if (!fs.existsSync(root)) return { errors, todos }
  const taken = productSkills(path.join(KIT_DIR, '..'))
  const entries = (d) => fs.readdirSync(d, { withFileTypes: true }).filter((e) => e.name !== '.DS_Store').sort((a, b) => (a.name < b.name ? -1 : 1))
  for (const entry of entries(root)) {
    const id = entry.name
    const at = `skills/${id}`
    if (!entry.isDirectory()) { errors.push(`${at}: only folders belong here, one for each skill`); continue }
    if (!ID.test(id)) errors.push(`${at}: a folder name has 2 to 50 small letters, digits and single hyphens`)
    if (taken.has(id)) errors.push(`${at}: the product already has a skill with this name; choose another`)
    let files = 0
    let bytes = 0
    const visit = (folder, prefix) => {
      for (const e of entries(folder)) {
        const rel = prefix + e.name
        const abs = path.join(folder, e.name)
        if (e.isSymbolicLink()) { errors.push(`${at}/${rel}: is a link; put the file itself here`); continue }
        if (e.isDirectory()) { visit(abs, `${rel}/`); continue }
        if (/^skill\.ya?ml$/i.test(rel)) { errors.push(`${at}/${rel}: is not allowed; the app would read it instead of SKILL.md`); continue }
        if (!FILES.test(rel)) { errors.push(`${at}/${rel}: is not allowed; a skill is text only: SKILL.md, further .md files, references/ and checklists/ with .md and .txt files, table-columns.yaml, LICENSE and NOTICE`); continue }
        const stat = fs.statSync(abs)
        const text = fs.readFileSync(abs, 'utf8')
        files += 1
        bytes += stat.size
        const limit = LARGEST[rel] ?? LARGEST.other
        if (stat.size > limit * 1024) errors.push(`${at}/${rel}: is larger than ${limit} KB`)
        if (process.platform !== 'win32' && stat.mode & 0o111) errors.push(`${at}/${rel}: is marked as a program; remove that with chmod -x`)
        if (text.startsWith('#!')) errors.push(`${at}/${rel}: is a script`)
        const token = listTokens(text)[0]
        if (token) errors.push(`${at}/${rel}: holds the token [[${token}]]; write the name itself, tokens are not replaced in skills of a brand`)
      }
    }
    visit(path.join(root, id), '')
    if (files - 1 > MOST.files || bytes > MOST.all * 1024) errors.push(`${at}: has more than ${MOST.files} files besides SKILL.md or more than ${MOST.all} KB`)

    const file = `${at}/SKILL.md`
    if (!fs.existsSync(path.join(root, id, 'SKILL.md'))) { errors.push(`${file}: is missing`); continue }
    const header = readHeader(fs.readFileSync(path.join(root, id, 'SKILL.md'), 'utf8'))
    if (header.problem) { errors.push(`${file}: ${header.problem}`); continue }
    if (!header.name) errors.push(`${file}: name is missing`)
    else if (header.name !== id) errors.push(`${file}: name is "${header.name}", must be the name of the folder, "${id}"`)
    if (!header.version?.length) errors.push(`${file}: version is missing, for example "version: 1.0.0"`)
    if (!header.languages.length) errors.push(`${file}: languages is missing, for example "languages: [zh-CN, en-US]"`)
    for (const l of header.languages) if (!canonicalLocale(l)) errors.push(`${file}: languages: "${l}" is not one of the languages in brand/locales.json`)
    if (!header.body) errors.push(`${file}: has no text below the header`)
    for (const [key, v] of Object.entries(header)) if (isTodo(v)) todos.push(`${file} ${key}: ${v.split('\n')[0].slice(0, 100)}`)
  }
  return { errors, todos }
}
