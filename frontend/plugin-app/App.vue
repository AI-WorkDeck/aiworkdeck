<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<script>export default {}</script>
<style>
html, body, #app, uni-app, uni-page, uni-page-wrapper, uni-page-body { height: 100%; margin: 0; min-width: 0; }
body { font-family: var(--awd-font-sans, -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif); color: var(--awd-text); background: var(--awd-surface); }
* { box-sizing: border-box; }
/* Plugin pages keep uni-h5's own modal (the host's AwdDialog bridge isn't installed here), whose
   word-break: break-all split words mid-word ("deli very", QA RC 0.94.0 N4). Break between words;
   overflow-wrap still wraps a single over-long token such as a file name. */
uni-modal .uni-modal__title, uni-modal .uni-modal__bd { word-break: normal; overflow-wrap: anywhere; }
</style>
