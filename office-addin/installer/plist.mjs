// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { tokenValues } from '../../brand/tools/lib/brand.mjs'
import { loaded } from '../brand.mjs'
import { element } from '../xml.mjs'

/** Info.plist of the Mac installer. The installer has a Chinese interface only and reads its names and colours from here. */
export function infoPlist(version) {
  const { ids } = loaded.brand
  const name = tokenValues(loaded, 'zh-CN').brand
  const light = loaded.palette.roles.light
  const entries = {
    CFBundleExecutable: 'installer',
    CFBundleIconFile: 'installer',
    CFBundleIdentifier: `${ids.desktop.appId.replace(/\.[^.]+$/, '')}.office-addin.installer`,
    CFBundleName: `${name} Office 插件安装器`,
    CFBundleDisplayName: `安装 ${name} Office 插件`,
    AWDProductName: name,
    AWDManifestName: `${ids.office.wpsAddinName || loaded.id}-manifest.xml`,
    ...(loaded.isDefault ? {} : { AWDAccent: light.accent, AWDAccentDark: light['accent-hover'] }),
    CFBundlePackageType: 'APPL',
    CFBundleShortVersionString: version,
    CFBundleVersion: version,
    LSMinimumSystemVersion: '11.0',
    NSHighResolutionCapable: true,
    NSPrincipalClass: 'NSApplication',
  }
  const lines = Object.entries(entries).map(([key, value]) => `  ${element('key', {}, key)}${value === true ? element('true') : element('string', {}, value)}\n`)
  return `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
${lines.join('')}</dict></plist>
`
}
