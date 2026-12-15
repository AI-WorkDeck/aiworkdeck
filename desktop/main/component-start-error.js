// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'
/**
 * dev-board#2420: a component service that fails to start (for example a Windows PC missing a system runtime)
 * used to show the raw Python traceback on the Components card, often unreadable, and logged nothing at error level.
 * The full cause now goes to the desktop log as an ERROR line; the screen gets one sentence in the app language. It names
 * each locale's Feedback button and asks the user to describe what they did: Feedback does not attach desktop.log
 * (that would change what user data we send; tracked separately).
 */
const COMPONENT_START_FAILED = {
  'en-US': "This component could not start on this computer. Restart AI WorkDeck and try again; if it still fails, use “Feedback” to tell us what you were doing.",
  'zh-CN': "该组件无法在这台电脑上启动。请重启 AI WorkDeck 后重试；如果仍然失败，请通过「反馈」告诉我们您当时在做什么。",
  'zh-TW': "此元件無法在這台電腦上啟動。請重新啟動 AI WorkDeck 後再試；如果仍然失敗，請透過「回饋」告訴我們您當時在做什麼。",
  'ar-SA': "تعذّر تشغيل هذا المكوّن على هذا الكمبيوتر. أعد تشغيل AI WorkDeck وحاول مرة أخرى؛ وإذا استمر الفشل، فاستخدم «ملاحظات» لتخبرنا بما كنت تفعله.",
  'de-DE': "Diese Komponente konnte auf diesem Computer nicht gestartet werden. Starten Sie AI WorkDeck neu und versuchen Sie es erneut; falls es weiterhin fehlschlägt, schildern Sie uns über „Feedback-Meldung“, was Sie gerade getan haben.",
  'el-GR': "Δεν ήταν δυνατή η εκκίνηση αυτού του στοιχείου σε αυτόν τον υπολογιστή. Επανεκκινήστε το AI WorkDeck και δοκιμάστε ξανά· αν εξακολουθεί να αποτυγχάνει, χρησιμοποιήστε το «Σχόλια» για να μας πείτε τι κάνατε.",
  'es-ES': "Este componente no pudo iniciarse en este equipo. Reinicie AI WorkDeck y vuelva a intentarlo; si sigue fallando, use «Comentarios» para contarnos qué estaba haciendo.",
  'fr-FR': "Ce composant n'a pas pu démarrer sur cet ordinateur. Redémarrez AI WorkDeck et réessayez ; si le problème persiste, utilisez « Commentaires » pour nous dire ce que vous faisiez.",
  'hi-IN': "यह घटक इस कंप्यूटर पर शुरू नहीं हो सका। AI WorkDeck को फिर से शुरू करके दोबारा कोशिश करें; अगर फिर भी विफल हो, तो \"फ़ीडबैक\" से हमें बताएँ कि आप क्या कर रहे थे।",
  'id-ID': "Komponen ini tidak dapat dijalankan di komputer ini. Mulai ulang AI WorkDeck lalu coba lagi; jika masih gagal, gunakan \"Masukan\" untuk memberi tahu kami apa yang sedang Anda lakukan.",
  'it-IT': "Questo componente non è riuscito ad avviarsi su questo computer. Riavvia AI WorkDeck e riprova; se continua a non funzionare, usa «Segnalazioni» per dirci cosa stavi facendo.",
  'ja-JP': "このコンポーネントはこのパソコンで起動できませんでした。AI WorkDeck を再起動してもう一度お試しください。それでも失敗する場合は「フィードバック」から、そのとき何をしていたかをお知らせください。",
  'ko-KR': "이 구성 요소를 이 컴퓨터에서 시작하지 못했습니다. AI WorkDeck을 다시 시작한 뒤 다시 시도하세요. 그래도 실패하면 \"피드백\"으로 당시 하던 작업을 알려 주세요.",
  'ms-MY': "Komponen ini tidak dapat dimulakan pada komputer ini. Mulakan semula AI WorkDeck dan cuba lagi; jika masih gagal, gunakan \"Maklum Balas\" untuk memberitahu kami apa yang sedang anda lakukan.",
  'nl-NL': "Dit onderdeel kon niet starten op deze computer. Start AI WorkDeck opnieuw en probeer het nog eens; lukt het dan nog niet, laat ons via \"Meldingen\" weten wat u aan het doen was.",
  'pt-BR': "Este componente não pôde ser iniciado neste computador. Reinicie o AI WorkDeck e tente de novo; se ainda falhar, use \"Comentários\" para nos contar o que você estava fazendo.",
  'ru-RU': "Не удалось запустить этот компонент на этом компьютере. Перезапустите AI WorkDeck и повторите попытку; если ошибка повторится, сообщите нам через «Отзыв», что вы делали.",
  'th-TH': "ไม่สามารถเริ่มคอมโพเนนต์นี้บนคอมพิวเตอร์เครื่องนี้ได้ โปรดรีสตาร์ต AI WorkDeck แล้วลองอีกครั้ง หากยังไม่สำเร็จ โปรดใช้ \"ข้อเสนอแนะ\" เพื่อบอกเราว่าคุณกำลังทำอะไรอยู่",
  'tr-TR': "Bu bileşen bu bilgisayarda başlatılamadı. AI WorkDeck'i yeniden başlatıp tekrar deneyin; yine başarısız olursa, ne yaptığınızı \"Geri Bildirim\" ile bize bildirin.",
  'vi-VN': "Không thể khởi động thành phần này trên máy tính này. Hãy khởi động lại AI WorkDeck rồi thử lại; nếu vẫn lỗi, hãy dùng \"Phản hồi\" để cho chúng tôi biết bạn đang làm gì.",
}

/**
 * Record the full cause at error level (desktop.log event + console) and return the sentence for the screen.
 * @param logEvent main.js logDesktopEvent(type, data): the JSONL desktop.log the team reads from Feedback
 */
function componentStartFailure(name, error, { logEvent = null, log = console, t = require('./app-language').t } = {}) {
  const detail = error && error.stack ? error.stack : String(error && error.message ? error.message : error)
  log.error(`[component-start] ${name || 'unknown'} failed to start: ${detail}`)
  if (logEvent) logEvent('component-start-failed', { level: 'error', service: name || 'unknown', cause: detail.slice(0, 8000) })
  return t(COMPONENT_START_FAILED)
}

module.exports = { COMPONENT_START_FAILED, componentStartFailure }
