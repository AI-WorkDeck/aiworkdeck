// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'
import path from 'node:path'

/**
 * Privacy texts that do not name a host from sites.<id>.hosts.fileDownloads: the app would send requests there that
 * the user was never told about. `texts` maps a file name to its text, per site.
 */
export function undeclaredDownloadHosts(sites, texts) {
  return Object.entries(sites).flatMap(([id, site]) => (site?.hosts?.fileDownloads || []).flatMap((host) => {
    const name = new RegExp(`(?<![\\w.-])${host.replaceAll('.', '\\.')}(?![\\w-]|\\.\\w)`)
    return Object.entries(texts[id] || {}).filter(([, text]) => !name.test(text)).map(([file]) => `${file}: does not name ${host}`)
  }))
}

/** Every privacy text of the default brand: the one in legal/ (both languages apart), those of each site, and the website copy. */
export function privacyTexts(root, brand) {
  const read = (rel) => fs.readFileSync(path.join(root, rel), 'utf8')
  const [zh, en] = read('legal/PRIVACY.md').split('## Part 1 — Platform services')
  if (!en) throw new Error('legal/PRIVACY.md: the English part was not found')
  return Object.fromEntries(Object.keys(brand.sites).filter((id) => brand.sites[id]?.legal).map((id) => {
    const dir = `brand/aiworkdeck/${brand.sites[id].legal.textsDir}`
    const own = fs.readdirSync(path.join(root, dir)).flatMap((lang) => ['privacy.md', 'mobile-privacy.md'].map((f) => `${dir}/${lang}/${f}`))
      .filter((rel) => fs.existsSync(path.join(root, rel)))
    const golden = `brand/fixtures/golden/website/legal-${id}.json`
    return [id, { 'legal/PRIVACY.md (Chinese)': zh, 'legal/PRIVACY.md (English)': en, ...Object.fromEntries([...own, golden].map((rel) => [rel, read(rel)])) }]
  }))
}
