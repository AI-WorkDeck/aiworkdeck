// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 连接账户之前的协议同意（登录后置设计 2026-09-29 §5.6，dev-board#1046），由所有连接账户的入口共用：
// 登录弹层、设置页粘 Key。勾选框绝不预勾选。
// 跨境单独同意不在这里取：只在选用可能离开中国内地的模型时问一次，发送前由后端的同意闸把关（dev-board#2650）。

import { acceptLegalAgreement } from '@/services/api.js'

// 《服务条款》《隐私政策》组合版本。协议实质内容变更时 +1 日期，
// 后端只记录「哪个版本在何时被同意过」（legal.userAgreement.*），不据此设闸。
export const AGREEMENT_VERSION = '2026-08-27'

/** 记下协议同意。失败不拦路：为一次记录失败把人挡在登录门外不划算。 */
export async function recordAccountConsents() {
  try {
    await acceptLegalAgreement(AGREEMENT_VERSION)
  } catch (e) {
    console.warn('记录协议同意失败（忽略）:', e && e.message)
  }
}
