#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Generates one validated Office add-in manifest per enabled site of the current brand into
// desktop/bundled/office-addin/manifest-<siteId>.xml, reusing office-addin/scripts/build-manifest.mjs
// so the desktop app bundles the exact same manifest as the standalone installers (dev-board#71).

import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { enabledSites, loadBrand } from '../../brand/tools/lib/brand.mjs'
import { renderManifestXml } from '../../office-addin/scripts/build-manifest.mjs'

const DESKTOP_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const REPO_DIR = path.resolve(DESKTOP_DIR, '..')
const TEMPLATE_PATH = path.join(REPO_DIR, 'office-addin', 'manifest.xml')
const DEFAULT_OUT_DIR = path.join(DESKTOP_DIR, 'bundled', 'office-addin')

/**
 * Render and write manifest-<siteId>.xml for every enabled site of `loaded`.
 * Removes stale manifest-*.xml files first so switching from a two-site brand to a one-site brand
 * never leaves an extra site file behind.
 */
export function prepareOfficeAddinManifests({
  loaded = loadBrand(),
  outDir = DEFAULT_OUT_DIR,
  templatePath = TEMPLATE_PATH,
} = {}) {
  const manifestSrc = fs.readFileSync(templatePath, 'utf8')
  fs.mkdirSync(outDir, { recursive: true })
  for (const name of fs.readdirSync(outDir)) {
    if (/^manifest-[a-z0-9_-]+\.xml$/i.test(name)) {
      fs.rmSync(path.join(outDir, name), { force: true })
    }
  }
  const written = []
  for (const siteId of enabledSites(loaded)) {
    const site = loaded.brand.sites[siteId]
    const cloudBackend = site && site.hosts && site.hosts.cloudBackend
    if (!cloudBackend || !/^https:\/\/[^\s/]+/.test(cloudBackend)) continue
    const baseUrl = `${cloudBackend.replace(/\/+$/, '')}/office-addin`
    const brandUrl = (site.web && site.web.origin) || ''
    const { xml } = renderManifestXml({ manifestSrc, loaded, baseUrl, brandUrl })
    const file = path.join(outDir, `manifest-${siteId}.xml`)
    fs.writeFileSync(file, xml, 'utf8')
    written.push({ siteId, file, baseUrl })
  }
  return written
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const outIdx = process.argv.indexOf('--out')
  const quiet = process.argv.includes('--quiet')
  const outDir = outIdx >= 0 && process.argv[outIdx + 1] ? path.resolve(process.argv[outIdx + 1]) : DEFAULT_OUT_DIR
  const written = prepareOfficeAddinManifests({ outDir })
  if (!quiet) {
    for (const item of written) {
      console.log(`[prepare-office-addin-manifests] ${item.siteId} -> ${path.relative(REPO_DIR, item.file)} (${item.baseUrl})`)
    }
  }
}
