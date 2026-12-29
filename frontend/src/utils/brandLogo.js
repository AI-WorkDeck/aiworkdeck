// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The logo with the name: the picture of the language and the theme on screen, when the brand has more than one.
import { ref } from 'vue'
import { LOCKUPS } from '../config/brand.js'
import { APP_THEME_EVENT, getResolvedTheme } from './appTheme.js'

let theme = null

/** For a computed value: { src, recolour }; recolour: there is no picture for dark, App.vue inverts this one. */
export function brandLogo(locale) {
  if (!theme) {
    theme = ref(getResolvedTheme())
    uni.$on(APP_THEME_EVENT, (now) => { theme.value = now })
  }
  const lockup = LOCKUPS[locale] || LOCKUPS.main
  return { src: (theme.value === 'dark' && lockup.dark) || lockup.light, recolour: !lockup.dark }
}
