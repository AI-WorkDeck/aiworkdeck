// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首次使用按次收费的服务之前告知单价（dev-board#2827）。纯逻辑，接线在同目录 priceNoticeGate.js。
// 只在确定花的是余额时才说；读不到档位、取不到价格就不说也不拦，下次再说。录音转写另有每次都问的 paidTranscribeConfirm.js。
import { priceRows } from './prices.js'

const SERVICE_IDS = { law: 'pkulaw', company: 'qichacha', ocr: 'ocr' }

const TOOL_SERVICES = {
  law_search: 'law', case_search: 'law', law_recognition: 'law', get_law_article: 'law',
  qichacha_query: 'company', qichacha_equity_penetration: 'company', qichacha_ipr: 'company',
}

/** 这个 AI 工具花的是哪项服务；不按次收费的是 '' */
export const paidServiceOfTool = (name) => (Object.hasOwn(TOOL_SERVICES, name) ? TOOL_SERVICES[name] : '')

export function createPriceNotice({ getServices, getPrices, getSite, showDialog, t, wasTold, markTold, timeoutMs = 1500 }) {
  async function quiet(fn) {
    let timer = null
    const timeout = new Promise((resolve) => { timer = setTimeout(() => resolve(null), timeoutMs) })
    try {
      return await Promise.race([Promise.resolve().then(fn).catch(() => null), timeout])
    } finally {
      clearTimeout(timer)
    }
  }

  /** 走平台余额、且官网给了价的那几项 */
  async function paidRows(services, site) {
    const state = await quiet(getServices)
    if (!state || !state.platformAvailable || !state.accountConnected) return []
    const paid = services.filter((name) => (state.services || [])
      .some((s) => s.service === SERVICE_IDS[name] && s.provider === 'platform' && !s.ownConnection))
    if (!paid.length) return []
    return priceRows(await quiet(getPrices), site).filter((row) => paid.includes(row.label))
  }

  const textOf = (rows, site) => rows
    .map((row) => `${t('prices.' + row.label)}  ${t('prices.' + row.unit, { price: row.from ? t('prices.from', { price: row.price }) : row.price })}`)
    .concat(site === 'intl' && rows.length ? [t('prices.rounded')] : [])
    .join('\n')

  return {
    /** 给本来就要问一次的窗口加的价格；没有就是 '' */
    async priceLines(services) {
      const site = await quiet(getSite)
      return site ? textOf(await paidRows(services, site), site) : ''
    },

    /** 首次使用时说一次。ask 时可以取消。返回 false = 用户取消，不要继续 */
    async tellPrice(services, { ask = false } = {}) {
      const site = await quiet(getSite)
      if (!site) return true
      const isNew = (name) => !wasTold(`${site}:${name}`)
      if (!services.some(isNew)) return true
      const rows = (await paidRows(services.filter(isNew), site)).filter((row) => isNew(row.label))
      if (!rows.length) return true
      const mark = () => rows.forEach((row) => markTold(`${site}:${row.label}`))
      if (!ask) mark()
      const result = await showDialog({ title: t('prices.listTitle'), content: textOf(rows, site), showCancel: ask })
      if (ask && !(result && result.confirm)) return false
      if (ask) mark()
      return true
    },
  }
}
