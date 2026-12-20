// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { createApp, h, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import Settings from '../../src/components/admin/CourtListenerConnectorCard.vue'
import Card from '../../src/components/legal/LegalReferenceCard.vue'
import Pane from '../../src/components/legal/LegalReferencePane.vue'
import { courtListenerReferences } from '../../src/utils/legalReferences.js'
const modules = import.meta.glob('../../src/locales/*/{courtlistener,common,mcp,legalReference}.js', { eager: true })
const messages = {}
for (const [path, mod] of Object.entries(modules)) {
  const [locale, ns] = path.split('/').slice(-2)
  ;(messages[locale] ||= {})[ns.replace('.js', '')] = mod.default
}
const i18n = createI18n({ legacy: true, locale: 'en-US', messages })
window.setLocale = locale => { i18n.global.locale = locale; document.documentElement.lang = locale; document.documentElement.dir = locale === 'ar-SA' ? 'rtl' : 'ltr' }
const row = { caseName: 'Acme Corp. v. Beacon Labs', citation: '999 F.3d 123', court: 'Synthetic Circuit', dateFiled: '2025-01-02', url: 'https://www.courtlistener.com/opinion/42/acme/' }
const references = courtListenerReferences({ source: 'courtlistener', tool: 'courtlistener_verify_citation', results: ['verified', 'ambiguous', 'not_found'].map(status => status === 'not_found' ? { citation: row.citation, status } : { ...row, status }) }, 'courtlistener_verify_citation', true)
const selected = ref(references[0])
window.openedUrls = []
createApp({ render: () => h('main', { class: 'fixture' }, [
  h('div', { class: 'settings' }, [h(Settings)]),
  h('div', { class: 'references' }, references.map(reference => h(Card, { reference, onOpen: value => { selected.value = value } }))),
  h('div', { class: 'reader' }, [h(Pane, { reference: selected.value, onOpenUrl: url => window.openedUrls.push(url) })]),
]) }).use(i18n).mount('#app')
window.ready = true
