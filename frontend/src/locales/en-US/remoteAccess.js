// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
export default {
  title: 'Remote access',
  description: 'When this is on, your other devices signed in to the same account can view the projects on this computer and chat with AI. Each new device must first be allowed here.',
  toggle: 'Allow remote access to this computer',
  pendingTitle: 'Devices waiting for you',
  codeLabel: 'Check number',
  codeHint: 'Look at the number shown on that device. Choose Allow only if it is exactly the same as the one here. If it differs, or this is not you, choose Deny.',
  allow: 'Allow',
  deny: 'Deny',
  devicesTitle: 'Allowed devices',
  noDevices: 'No devices allowed yet.',
  lastUsed: 'Last used: {time}',
  unusedNote: 'Devices not used for 30 days are removed automatically.',
  revoke: 'Remove',
  revokeTitle: 'Remove this device?',
  revokeContent: '"{name}" will lose access to this computer immediately. To use it again, it must ask again and be allowed here.',
  unnamed: 'Unnamed device',
  failed: 'That did not work. Please try again.',
}
