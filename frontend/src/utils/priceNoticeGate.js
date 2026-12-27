// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首次告知单价的接线（dev-board#2827）：法规检索、企业信息、扫描识别花余额之前都经这里。
import { getPlatformPrices, getPlatformServices } from '@/services/api.js'
import { showDialog } from '@/utils/dialog.js'
import { t } from '@/i18n'
import { activeSite, loadSiteLinks } from '@/utils/siteLinks.js'
import { createPriceNotice } from '@/utils/priceNotice.js'

const storageKey = (key) => 'awd:price-told:' + key

export const { tellPrice, priceLines } = createPriceNotice({
  getServices: getPlatformServices,
  getPrices: getPlatformPrices,
  getSite: async () => { await loadSiteLinks(); return activeSite() },
  showDialog,
  t,
  wasTold: (key) => !!uni.getStorageSync(storageKey(key)),
  markTold: (key) => uni.setStorageSync(storageKey(key), '1'),
})
