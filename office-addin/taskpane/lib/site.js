// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 官网站点映射与外链打开（dev-board#198 充值入口）。
 *
 * 为什么充值不做进任务窗格：插件云后端是多租户，刻意不保存用户的 awdk_ Key
 * （明文不落库，PlatformAiKeyService 只存派生的 runtime key），而发起支付要
 * 以用户身份调官网收银台；`/api/account/recharge` 那条链是机器级（桌面单机版
 * 专用，云端普通租户被 MachineAccountGuard 拦下）。所以付费永远发生在官网
 * 账户页，插件端负责把入口放到点上。
 *
 * 站点映射走白名单而不是「去掉 addin. 前缀」的通用规则：私有部署
 * （addin.yourfirm.com）推导出来的主域上并没有充值页，错链接比没链接更糟。
 */
import { sites } from '#brand'
import { BRAND_SITES, sells } from './brand.js'
import { normalizeBaseUrl } from './settings.js'

// 品牌的插件云后端主机名 → 同一站点的官网（有不带 www 的别名就用别名）
const OFFICIAL_SITES = Object.fromEntries(BRAND_SITES.map((site) =>
  [new URL(site.hosts.cloudBackend).hostname, site.web.aliases?.[0] || site.web.origin]))

/** 这台后端属于哪个站点；私有部署算默认站点。 */
function siteOf(serverUrl) {
  const base = normalizeBaseUrl(serverUrl)
  return Object.keys(sites).find((id) => sites[id]?.hosts && URL.canParse(base) && new URL(sites[id].hosts.cloudBackend).hostname === new URL(base).hostname) || sites.default
}

/** 这台后端的站点卖不卖充值：不卖时不出充值入口，额度用完的提示改为请用户联系运营方。 */
export function sellsTopUp(serverUrl) {
  return sells(siteOf(serverUrl), 'topUp')
}

/** 充值按钮的悬停说明提到了套餐，站点不卖套餐时只写「充值」。 */
export function rechargeTitleKey(serverUrl) {
  return sells(siteOf(serverUrl), 'pro') ? 'rechargeTitle' : 'recharge'
}

/** 充值入口：官网账户页；站点不卖充值或不是官方后端时回空串，入口隐藏。 */
export function rechargeUrl(serverUrl) {
  return sellsTopUp(serverUrl) ? accountUrl(serverUrl) : ''
}

/** 官网账户页（/account 自动按 locale 跳转）。非官方后端回空串。 */
function accountUrl(serverUrl) {
  const base = normalizeBaseUrl(serverUrl)
  if (!base) return ''
  try {
    const host = new URL(base).hostname
    const site = OFFICIAL_SITES[host]
    return site ? site + '/account' : ''
  } catch (e) {
    return ''
  }
}

/**
 * 官网注册页（AppSource 政策 1100.5.7.1：登录页必须给出注册入口）。
 *
 * 与充值是同一页：官网账户页 `/account` 未登录时就是 Sign in / Register 两个页签，
 * 而且两站都是「验证码即登录」——首次用邮箱/手机号验证码登录会自动建号，所以不存在
 * 一个单独的注册 URL。非官方后端回空串（私有部署的账户体系不在我们手里，入口隐藏）。
 */
export function signUpUrl(serverUrl) {
  return accountUrl(serverUrl)
}

/**
 * 官网法律文件（服务条款 / 隐私政策），同站根 `/legal/terms`、`/legal/privacy`，
 * 路径按 locale 自动跳转。白名单同 accountUrl；kind 不认识或非官方后端回空串。
 *
 * @param kind 'terms' | 'privacy' | 'ai-models'（平台 AI 模型与接收方名单）
 */
export function legalUrl(serverUrl, kind) {
  if (!['terms', 'privacy', 'ai-models'].includes(kind)) return ''
  const account = accountUrl(serverUrl)
  if (!account) return ''
  return account.replace(/\/account$/, '/legal/' + kind)
}

/**
 * 在系统浏览器打开外链。Office 任务窗格里 window.open 在部分宿主（Mac Word 的
 * WKWebView）会被吞，官方姿势是 Office.context.ui.openBrowserWindow；
 * WPS 任务窗格的对应姿势是 wps.OAAssist.ShellExecute（官方 wpsjs 模板 util.js
 * 同款用法）；两者都没有时回退 window.open。
 */
export function openExternal(url) {
  if (!url) return
  try {
    if (typeof Office !== 'undefined' && Office.context && Office.context.ui
        && typeof Office.context.ui.openBrowserWindow === 'function') {
      Office.context.ui.openBrowserWindow(url)
      return
    }
  } catch (e) {
    // 落到下一条通路
  }
  try {
    if (typeof wps !== 'undefined' && wps && wps.OAAssist
        && typeof wps.OAAssist.ShellExecute === 'function') {
      wps.OAAssist.ShellExecute(url)
      return
    }
  } catch (e) {
    // 落到 window.open
  }
  try {
    window.open(url, '_blank', 'noopener')
  } catch (e) {
    // 打不开就算了：按钮场景没有更好的兜底
  }
}
