// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 助理头像「色调:字」（dev-board#2588）的读写，纯函数。
export const AVATAR_TONES = ['pine', 'slate', 'sand', 'plum', 'ink']

/** 取一个字；CJK 取首字，拉丁字母大写 */
export const firstGlyph = text => ([...String(text || '').trim()][0] || '').toLocaleUpperCase()

export function parseAvatar(avatar, name = '') {
  const raw = String(avatar || '')
  const at = raw.indexOf(':')
  const tone = at > 0 ? raw.slice(0, at) : ''
  return {
    tone: AVATAR_TONES.includes(tone) ? tone : AVATAR_TONES[0],
    glyph: firstGlyph(at > 0 ? raw.slice(at + 1) : '') || firstGlyph(name),
  }
}

/** 头像上的字就是 from 的首字时换成 to 的首字；别的字是用户自己选的，不动。 */
export function swapInitial(avatar, from, to) {
  const { tone, glyph } = parseAvatar(avatar)
  return glyph && from !== to && glyph === firstGlyph(from) ? formatAvatar({ tone, glyph: to }) : avatar
}

export const formatAvatar = ({ tone, glyph }) => `${AVATAR_TONES.includes(tone) ? tone : AVATAR_TONES[0]}:${firstGlyph(glyph)}`
