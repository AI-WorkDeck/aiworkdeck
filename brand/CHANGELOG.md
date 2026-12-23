<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Changes to the brand folder format

Each entry says what a brand folder must add. New optional keys have a neutral default (feature off, link hidden) and
never fall back to a value of the default brand. `schemaVersion` goes up only when a brand must change something.

## schemaVersion 1

First version.

Added later, all optional:

- `pricing.json`: what the brand sells. Without it nothing is sold or shown. Product ids have at most 40 characters.
- `features.community`, `features.chatRoom`, `features.quiz`, `features.membershipTiers`: off when absent.
- `skills/`: AI skills of your own. Without the folder the app has only ours.
- `assets.logo.locales`: another lockup for single languages. When absent, every language uses `assets.logo.lockup`.
