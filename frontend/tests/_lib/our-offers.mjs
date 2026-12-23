// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// For tests that evaluate a source with new Function (global scope): the site in use and what our own brand sells there.
import { canTopUp, planPrices } from '../../src/utils/offers.js'

Object.assign(globalThis, { canTopUp, planPrices, siteLinks: () => ({ current: 'cn' }) })
