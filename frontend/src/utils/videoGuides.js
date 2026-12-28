// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { loadSiteLinks } from '@/utils/siteLinks.js'
import { openExternalUrl } from '@/utils/externalLink.js'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { LOCALE_REGISTRY } from '@/locales/registry.js'

/** Videos the app links to directly. Each one answers the question of the place it stands in; ids as in lib/videos.ts of the website. */
export const VIDEO_GUIDES = {
  phoneSync: 'ep-lit-01',
  evidence: 'ep-lit-04',
  versions: 'ep-lit-10',
}

/** Address of the website's video page, or of one video, on the site in use and in the app's language. */
export function videoGuideUrl(site, locale, id = '') {
  const entry = LOCALE_REGISTRY.find((l) => l.code === locale)
  const url = `${site.baseUrl}/${entry ? entry.slug : 'en'}/videos${id ? '/' + id : ''}`
  // Without this the international site sends visitors in mainland China to the mainland site
  return site.current === 'intl' ? url + '?site=intl' : url
}

/** Opens it in the browser, so the video can stand next to the app. */
export async function openVideoGuide(id = '') {
  openExternalUrl(videoGuideUrl(await loadSiteLinks(), getAppLanguage(), id))
}
