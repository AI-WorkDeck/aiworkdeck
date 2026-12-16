<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Local demo

The anonymous Docker demo has been retired because loopback access alone does not establish which OS user owns the backend. Existing demo volumes and files are preserved. Do not delete them to upgrade.

Use the authenticated one-command [quickstart](getting-started.md):

```bash
./scripts/quickstart.sh
```

Prerequisites: a running Docker daemon with Compose v2, JDK 21, Maven 3, Node.js 20+ and an installed Chrome/Edge browser (Chromium also works on Linux). The command creates its own account and browser profile and opens the seeded demo automatically. No manual login or model key is required.

The replacement authenticated Docker entry is planned for 0.95.1 (tracked in the maintainer backlog as dev-board 2447). The old container command and `demo/run.sh` deliberately fail before modifying data. A warmed build is not evidence of fresh-clone setup time; actual stage timings are recorded by the quickstart acceptance job.
