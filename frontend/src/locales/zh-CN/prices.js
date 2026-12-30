// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 价格文案（dev-board#2827）：取自官网价格页已批准的 20 种语言文本，改动先改官网再同步。数字一律由 utils/prices.js 从官网回答里取。

export default {
  desc: '不过期，用多少扣多少。',
  contracts: '{amount} 大约能审 {count} 份 10 页左右的合同',
  laws: '{amount} 大约能查 {count} 次法规或案例',
  aiUse: '{monthly} 的 AI 用量，每周最多 {weekly}',
  aiUseNoWeek: '每 30 天 {monthly} 的 AI 用量',
  storage: '{size} 云空间',
  listTitle: '每项多少钱',
  law: '法规、案例检索',
  ocr: '扫描件识别',
  asr: '录音转文字',
  company: '企业信息',
  perCall: '{price} / 次',
  perPage: '{price} / 页',
  perHour: '{price} / 小时',
  from: '{price} 起',
  rounded: '金额四舍五入到分。',
  proTitle: '个人 Pro',
  proTerms: '每次 30 天，前 {months} 次 {intro}，之后 {standard}。',
  proPrice: '{price} / 30 天',
  noRenewal: '不自动扣款。',
  proCta: '看看个人 Pro',
  unavailable: '暂时查不到价格，没有扣费。',
  go: '继续',
  retry: '重试',
  notNow: '先不用',
}
