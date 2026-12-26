// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The sample contract for a new user with a blank Word document. Microsoft Word only.
/* global Word */
import { detectHost, hostFamily } from './hostBridge.js'

/** true / false, or null when this is not Microsoft Word or the document cannot be read */
export async function wordDocumentIsBlank() {
  if (hostFamily() !== 'office' || detectHost() !== 'word') return null
  try {
    return await Word.run(async (context) => {
      const { body } = context.document
      const { inlinePictures, tables } = body
      body.load('text'); inlinePictures.load('items'); tables.load('items')
      await context.sync()
      return !body.text.trim() && !inlinePictures.items.length && !tables.items.length
    })
  } catch (e) {
    return null
  }
}

/**
 * Is this person new? Only the add-in's own workspace can say so: a matter without conversations is
 * still a matter, and the sample must not be saved in it. null = not known, so nothing is offered.
 */
export async function isFirstUse(defaultProject, loadConversations) {
  if (!defaultProject) return null
  try {
    return !(await loadConversations({ strict: true })).length
  } catch (e) {
    return null
  }
}

/**
 * Inserts the sample, then sends the request. workspace() gives the id of the add-in's own workspace, or
 * '' when a matter is selected: a matter picked while the sample goes in must not get the request.
 */
export async function runSample(workspace, insert, send) {
  const own = workspace()
  if (!own) return
  await insert()
  if (workspace() === own) await send()
}

/** Adds the sample to a blank document. Throws when the document is not blank any more. */
export async function insertSampleContract(chinese) {
  if (await wordDocumentIsBlank() !== true) throw new Error('document is not blank')
  const response = await fetch(`./sample-contract-${chinese ? 'zh' : 'en'}.docx`)
  if (!response.ok) throw new Error(`sample ${response.status}`)
  const bytes = new Uint8Array(await response.arrayBuffer())
  let binary = ''
  for (const byte of bytes) binary += String.fromCharCode(byte)
  await Word.run(async (context) => {
    const { document } = context
    document.load('changeTrackingMode')
    await context.sync()
    const mode = document.changeTrackingMode
    // The sample itself is not a revision; the AI's changes to it are
    document.changeTrackingMode = 'Off'
    document.body.insertFileFromBase64(btoa(binary), 'Start')
    await context.sync()
    document.changeTrackingMode = mode
    await context.sync()
  })
}
