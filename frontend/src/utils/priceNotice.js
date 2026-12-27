// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首次使用按次收费的服务之前说单价、问一次（dev-board#2827）。纯逻辑，接线在同目录 priceNoticeGate.js。
// 要不要问、问什么价都由后端 price-notice 端点回答（它也管「点过继续」的记录和 24 小时内的上次价格）；
// 拿不到价格就不调用收费服务。AI 在对话里用的收费工具由后端自己停下来问，不经这里。录音转写另有每次都问的 paidTranscribeConfirm.js。
import { priceRows } from './prices.js'

const SERVICE_IDS = { law: 'pkulaw', company: 'qichacha', ocr: 'ocr' }
const labelOf = (id) => Object.keys(SERVICE_IDS).find((label) => SERVICE_IDS[label] === id)

/** timeoutMs 比后端等官网的 5 秒略长 */
export function createPriceNotice({ getNotice, agree, showDialog, t, timeoutMs = 8000 }) {
  /** { payer, ask, text }：payer 是价格给哪个账户看的；ask 空 = 不用问；text 为 null = 查不到价格。问不到也算查不到，不当成免费 */
  async function look(services, always) {
    let timer = null
    const late = new Promise((resolve) => { timer = setTimeout(() => resolve(null), timeoutMs) })
    try {
      const ids = services.map((name) => SERVICE_IDS[name])
      const notice = await Promise.race([Promise.resolve().then(() => getNotice(ids, always)).catch(() => null), late])
      if (!notice || !Array.isArray(notice.ask)) return { payer: '', ask: ids, text: null }
      const { site, ask, payer = '' } = notice
      const labels = ask.map(labelOf)
      const rows = priceRows(notice, site).filter((row) => labels.includes(row.label))
      return { payer, ask, text: site && rows.length === ask.length ? textOf(rows, site) : null }
    } finally {
      clearTimeout(timer)
    }
  }

  const textOf = (rows, site) => rows
    .map((row) => `${t('prices.' + row.label)}  ${t('prices.' + row.unit, { price: row.from ? t('prices.from', { price: row.price }) : row.price })}`)
    .concat(site === 'intl' ? [t('prices.rounded')] : [])
    .join('\n')

  /** 「暂时查不到价格，没有扣费」：true = 重试 */
  const askRetry = async () => !!(await showDialog({
    content: t('prices.unavailable'), showCancel: true, confirmText: t('prices.retry'), cancelText: t('prices.notNow'),
  }))?.confirm

  /** 一直问到有价格或不用问为止；用户点「先不用」时是 null */
  async function known(services, always) {
    for (;;) {
      const found = await look(services, always)
      if (!found.ask.length || found.text !== null) return found
      if (!await askRetry()) return null
    }
  }

  return {
    /** 首次使用时说单价并问一次。false = 不要继续；{ payer } = 可以，调用时把 payer 带上：换了账户后端就不调用 */
    async tellPrice(services) {
      for (;;) {
        const found = await known(services, false)
        if (!found) return false
        if (!found.ask.length) return { payer: found.payer }
        const result = await showDialog({
          title: t('prices.listTitle'), content: found.text, showCancel: true, confirmText: t('prices.go'), cancelText: t('prices.notNow'),
        })
        if (!(result && result.confirm)) return false
        // agreed=false：看价格时换了账户或网站，按现在的再问
        const saved = await Promise.resolve().then(() => agree(found.payer, found.ask)).catch(() => null)
        if (saved && saved.agreed) return { payer: found.payer }
      }
    },

    /** 本来就要问一次的窗口里写的价格：'' = 不从余额扣，null = 查不到 */
    async priceLines(services) {
      const found = await look(services, true)
      return found.ask.length ? found.text : ''
    },

    /** 同上，查不到时先给「重试 / 先不用」：{ text, payer }；null = 用户先不用 */
    async knownPriceLines(services) {
      const found = await known(services, true)
      return found && { text: found.ask.length ? found.text : '', payer: found.payer }
    },
  }
}

/** 一张卡片上的价格：set({ state: 'loading' | 'ready' | 'unknown', text })；迟到的旧回答丢掉。account() 变了 = 换了账户 */
export function createCardPrice(priceLines, set, account = () => 0) {
  let turn = 0, asked
  return {
    async load() {
      const mine = ++turn
      asked = account()
      set({ state: 'loading', text: '' })
      const text = await priceLines()
      if (mine === turn) set(text === null ? { state: 'unknown', text: '' } : { state: 'ready', text })
    },
    /** 卡上的价格还是给现在这个账户看的；不是就重新取价，这一次点击不算 */
    current() {
      if (asked === account()) return true
      this.load()
      return false
    },
    stop() { turn++ },
  }
}
