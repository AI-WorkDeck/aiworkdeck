// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
export default {
  title: 'Check connection',
  note: 'If phone delivery, sign-in or remote access can\'t connect, check here to see why.',
  checking: 'Checking…',
  ok: 'Connected.',
  proxyPassword: 'The company network\'s proxy asks for a password, which is not supported yet.',
  inspected: 'The company network is inspecting encrypted connections.',
  blocked: 'The company network\'s proxy does not allow this address.',
  unreachable: 'Could not connect. The computer may be offline, or the network may not allow this address.',
  serverTrouble: 'Connected, but the service is not responding normally right now. Try again later.',
  askIt: 'Ask your IT team to allow the addresses below, or try another network:',
  copy: 'Copy for IT',
  itMessage: 'Please allow the following addresses used by [[brand]] on the company network (HTTPS):\n{addresses}\nPlease allow long-lasting connections, do not require a proxy password, and do not inspect encrypted connections to these addresses.',
  failed: 'The check did not finish. Try again.',
}
