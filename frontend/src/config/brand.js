// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The brand this app was built for (brand/README.md).
import { features } from '#brand'

/** false: the brand has light colours only, so there is no dark choice and a dark system changes nothing. */
export const DARK_MODE = features.darkMode !== false
