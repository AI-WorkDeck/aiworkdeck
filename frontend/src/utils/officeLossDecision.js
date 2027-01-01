// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { contentSha256 } from './localContentProtocol.js'

/** Match the server export receipt; retained:false explicitly means no durable draft exists. */
export async function confirmOfficeDraft({ bytes, revision, serverDraft }) {
  if (!serverDraft?.id || serverDraft.revision !== revision || serverDraft.size !== bytes.length ||
      await contentSha256(bytes) !== serverDraft.sha256) throw new Error('Recovery draft receipt does not match')
}

/** One loaded document's choices. Persisting a draft is never permission to replace its source. */
export class OfficeLossDecision {
  constructor({ confirmDraft, choose, saveCopy, retrySave }) {
    this.confirmDraft = confirmDraft
    this.choose = choose
    this.saveCopy = saveCopy
    this.retrySave = retrySave
    this.epoch = 0
    this.open(null)
  }

  open(documentId) {
    this.epoch++
    this.documentId = documentId
    this.decisions = new Map()
    this.accepted = new Map()
    this.question = null
    this.waiting = false
    this.error = null
    this.durable = null
    this.writing = Promise.resolve()
  }

  async check(bytes, findings, metadata = {}, { allowQuestion = true } = {}) {
    if (!findings.length) return true
    findings = findings.filter(finding => !this.accepted.has(finding.kind))
    if (!findings.length) return true
    const key = JSON.stringify(findings.map(({ kind, fingerprint }) => ({ kind, fingerprint })).sort((a, b) => a.kind.localeCompare(b.kind))), epoch = this.epoch
    if (this.decisions.get(key) === 'overwrite') return true
    const draft = { ...metadata, documentId: this.documentId, bytes: bytes.slice(), findings }
    const persist = async () => {
      if (await this.confirmDraft(draft) === false) throw new Error('Recovery draft was superseded')
      if (epoch === this.epoch) this.durable = draft
    }
    this.writing = this.writing.then(persist, persist)
    await this.writing
    if (epoch !== this.epoch) return false
    this.waiting = true
    if (allowQuestion && !this.question && !this.decisions.has(key)) {
      this.decisions.set(key, 'waiting')
      const promise = Promise.resolve().then(() => this.ask(key, findings, epoch))
      this.question = { key, promise }
      // Dialog or copy failure leaves the source protected; the host can show the error.
      promise.catch(error => { if (epoch === this.epoch) this.error = error })
    }
    return false
  }

  async ask(key, findings, epoch) {
    try {
      const action = await this.choose({ findings, defaultAction: 'copy', actions: ['copy', 'overwrite'] })
      if (epoch !== this.epoch) return
      if (action === 'overwrite') {
        this.accept(findings)
        this.decisions.set(key, action)
        this.waiting = false
        await this.retrySave?.()
      } else if (action === 'copy') {
        // A later autosave may have updated the protected draft while the question was open.
        let writing
        do { writing = this.writing; await writing } while (writing !== this.writing)
        if (epoch !== this.epoch) return
        await this.saveCopy?.(this.durable)
        if (epoch === this.epoch) this.decisions.set(key, 'copy')
      }
    } catch (error) {
      if (epoch === this.epoch) this.error = error
    } finally {
      if (epoch === this.epoch) this.question = null
    }
  }

  accept(findings) { for (const finding of findings) this.accepted.set(finding.kind, finding.fingerprint) }

  whenChoiceSettled() { return this.question?.promise || Promise.resolve() }
}
