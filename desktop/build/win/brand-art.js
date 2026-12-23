// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Runs in the installer picture pages. scripts/installer-art.mjs writes `brandArt` into the page first: name, icon,
// tagline and the palette roles as "r, g, b", used as rgb(var(--accent)) or rgba(var(--accent), 0.3).
/* global brandArt */
for (const [role, rgb] of Object.entries(brandArt.colours)) document.documentElement.style.setProperty('--' + role, rgb)
document.addEventListener('DOMContentLoaded', () => {
  for (const el of document.querySelectorAll('.wordmark, .brand, .name')) el.textContent = brandArt.name
  for (const el of document.querySelectorAll('.logo')) el.src = brandArt.icon
  if (brandArt.tagline) for (const el of document.querySelectorAll('.tagline')) el.textContent = brandArt.tagline
  // SVG attributes do not take var(); styles do
  for (const attr of ['fill', 'stroke', 'stop-color']) {
    for (const el of document.querySelectorAll(`[${attr}*="var("]`)) el.style.setProperty(attr, el.getAttribute(attr))
  }
})
