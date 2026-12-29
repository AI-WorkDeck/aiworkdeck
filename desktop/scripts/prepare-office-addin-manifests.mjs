#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Generates one validated Office add-in manifest per enabled site of the current brand into
// desktop/bundled/office-addin/manifest-<siteId>.xml, reusing office-addin/scripts/build-manifest.mjs
// so the desktop app bundles the exact same manifest as the standalone installers (dev-board#71).

import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { enabledSites, loadBrand } from '../../brand/tools/lib/brand.mjs'
import { renderManifestXml } from '../../office-addin/scripts/build-manifest.mjs'

const DESKTOP_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const REPO_DIR = path.resolve(DESKTOP_DIR, '..')
const TEMPLATE_PATH = path.join(REPO_DIR, 'office-addin', 'manifest.xml')
const DEFAULT_OUT_DIR = path.join(DESKTOP_DIR, 'bundled', 'office-addin')

function sleepWinRetry(attempt) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 5 * (attempt + 1))
}

function writeAtomic(file, text) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  const tmp = `${file}.${process.pid}.${crypto.randomBytes(6).toString('hex')}.tmp`
  try {
    fs.writeFileSync(tmp, text, 'utf8')
    for (let attempt = 0; ; attempt++) {
      try {
        fs.renameSync(tmp, file)
        break
      } catch (err) {
        if (process.platform !== 'win32' || (err.code !== 'EPERM' && err.code !== 'EACCES' && err.code !== 'EBUSY') || attempt >= 15) {
          throw err
        }
        sleepWinRetry(attempt)
      }
    }
  } catch (err) {
    try { fs.unlinkSync(tmp) } catch {}
    throw err
  }
}

function removeQuiet(file) {
  for (let attempt = 0; ; attempt++) {
    try {
      fs.rmSync(file, { force: true })
      return
    } catch (err) {
      if (err && err.code === 'ENOENT') return
      if (process.platform !== 'win32' || (err.code !== 'EPERM' && err.code !== 'EACCES' && err.code !== 'EBUSY') || attempt >= 15) {
        throw err
      }
      sleepWinRetry(attempt)
    }
  }
}

/**
 * Render and write manifest-<siteId>.xml for every enabled site of `loaded`.
 * Brands without optional `ids.office.addinId` (brand-schema.json) skip generation cleanly while
 * removing any stale manifest-*.xml files so switching brands never leaves extra files behind.
 * Writes atomically (safe under concurrent writers on Windows, dev-board#3013).
 */
export function prepareOfficeAddinManifests({
  loaded = loadBrand(),
  outDir = DEFAULT_OUT_DIR,
  templatePath = TEMPLATE_PATH,
} = {}) {
  fs.mkdirSync(outDir, { recursive: true })
  const addinId = String((loaded && loaded.brand && loaded.brand.ids && loaded.brand.ids.office && loaded.brand.ids.office.addinId) || '').trim()
  const written = []
  const expectedNames = new Set()
  if (addinId) {
    const manifestSrc = fs.readFileSync(templatePath, 'utf8')
    for (const siteId of enabledSites(loaded)) {
      const site = loaded.brand.sites[siteId]
      const cloudBackend = site && site.hosts && site.hosts.cloudBackend
      if (!cloudBackend || !/^https:\/\/[^\s/]+/.test(cloudBackend)) continue
      const baseUrl = `${cloudBackend.replace(/\/+$/, '')}/office-addin`
      const brandUrl = (site.web && site.web.origin) || ''
      const { xml } = renderManifestXml({ manifestSrc, loaded, baseUrl, brandUrl })
      const fileName = `manifest-${siteId}.xml`
      const file = path.join(outDir, fileName)
      writeAtomic(file, xml)
      expectedNames.add(fileName)
      written.push({ siteId, file, baseUrl })
    }
  }
  for (const name of fs.readdirSync(outDir)) {
    if (/^manifest-[a-z0-9_-]+\.xml$/i.test(name) && !expectedNames.has(name)) {
      removeQuiet(path.join(outDir, name))
    }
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
