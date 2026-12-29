<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template><view class="portal"><DdClientWorkspace portal /><footer>{{ $t('common.productName') }}<span v-if="sourceUrl"> · <a :href="sourceUrl" target="_blank" rel="noopener">{{ $t('ddWorkflow.client.sourceCode') }}</a></span></footer></view></template>
<script>
import DdClientWorkspace from '@/components/dd/DdClientWorkspace.vue'
import { SOURCE_URL } from '@/config/brand.js'
export default { name: 'ClientPortal', components: { DdClientWorkspace }, data: () => ({ sourceUrl: SOURCE_URL }) }
</script>
<style scoped>
.portal{height:100vh;background:var(--awd-bg);display:flex;flex-direction:column}.portal>:first-child{flex:1;min-height:0}footer{padding:10px 18px;color:var(--awd-text-3);font-size:var(--awd-panel-fs-meta);border-top:1px solid var(--awd-border)}a{color:var(--awd-accent-text)}
</style>
