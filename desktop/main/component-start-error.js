// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
'use strict'
/**
 * dev-board#2420: a component service that fails to start (for example a Windows PC missing a system runtime)
 * used to show the raw Python traceback on the Components card, often unreadable, and logged nothing at error level.
 * The full cause now goes to the desktop log as an ERROR line; the screen gets one sentence in the app language.
 */
const COMPONENT_START_FAILED = {
  'en-US': 'This component could not start on this computer. The details were saved in the app log; please send it with Feedback so we can fix it.',
  'zh-CN': '该组件无法在这台电脑上启动。详细原因已写入应用日志，请通过「反馈」把日志发给我们，以便修复。',
  'zh-TW': '此元件無法在這台電腦上啟動。詳細原因已寫入應用程式記錄，請透過「意見回饋」把記錄傳給我們，以便修正。',
  'ar-SA': 'تعذّر تشغيل هذا المكوّن على هذا الكمبيوتر. حُفظت التفاصيل في سجل التطبيق؛ يُرجى إرساله عبر «الملاحظات» لنتمكن من الإصلاح.',
  'de-DE': 'Diese Komponente konnte auf diesem Computer nicht gestartet werden. Die Details stehen im App-Protokoll; bitte senden Sie es über „Feedback“, damit wir den Fehler beheben können.',
  'el-GR': 'Δεν ήταν δυνατή η εκκίνηση αυτού του στοιχείου σε αυτόν τον υπολογιστή. Οι λεπτομέρειες αποθηκεύτηκαν στο αρχείο καταγραφής της εφαρμογής· στείλτε το μέσω «Σχόλια» για να το διορθώσουμε.',
  'es-ES': 'Este componente no pudo iniciarse en este equipo. Los detalles se guardaron en el registro de la aplicación; envíelo mediante «Comentarios» para que podamos corregirlo.',
  'fr-FR': "Ce composant n'a pas pu démarrer sur cet ordinateur. Les détails ont été enregistrés dans le journal de l'application ; envoyez-le via « Commentaires » afin que nous puissions corriger le problème.",
  'hi-IN': 'यह घटक इस कंप्यूटर पर शुरू नहीं हो सका। विवरण ऐप लॉग में सहेज दिया गया है; कृपया उसे "फ़ीडबैक" से भेजें ताकि हम इसे ठीक कर सकें।',
  'id-ID': 'Komponen ini tidak dapat dijalankan di komputer ini. Detailnya disimpan di log aplikasi; kirimkan melalui Masukan agar kami bisa memperbaikinya.',
  'it-IT': "Questo componente non è riuscito ad avviarsi su questo computer. I dettagli sono stati salvati nel registro dell'app; invialo tramite «Feedback» così possiamo risolvere il problema.",
  'ja-JP': 'このコンポーネントはこのパソコンで起動できませんでした。詳細はアプリのログに保存しました。修正のため「フィードバック」からログを送ってください。',
  'ko-KR': '이 구성 요소를 이 컴퓨터에서 시작하지 못했습니다. 자세한 내용은 앱 로그에 저장되었습니다. 문제를 고칠 수 있도록 "피드백"으로 로그를 보내 주세요.',
  'ms-MY': 'Komponen ini tidak dapat dimulakan pada komputer ini. Butirannya disimpan dalam log aplikasi; sila hantarkannya melalui Maklum Balas supaya kami boleh membetulkannya.',
  'nl-NL': 'Dit onderdeel kon niet starten op deze computer. De details staan in het app-logboek; stuur het via Feedback zodat we het kunnen oplossen.',
  'pt-BR': 'Este componente não pôde ser iniciado neste computador. Os detalhes foram salvos no registro do app; envie-o pelo Feedback para que possamos corrigir.',
  'ru-RU': 'Не удалось запустить этот компонент на этом компьютере. Подробности сохранены в журнале приложения; отправьте его через «Отзыв», чтобы мы могли исправить ошибку.',
  'th-TH': 'ไม่สามารถเริ่มคอมโพเนนต์นี้บนคอมพิวเตอร์เครื่องนี้ได้ รายละเอียดถูกบันทึกไว้ในบันทึกของแอปแล้ว โปรดส่งผ่าน "ความคิดเห็น" เพื่อให้เราแก้ไข',
  'tr-TR': 'Bu bileşen bu bilgisayarda başlatılamadı. Ayrıntılar uygulama günlüğüne kaydedildi; düzeltebilmemiz için lütfen Geri Bildirim ile gönderin.',
  'vi-VN': 'Không thể khởi động thành phần này trên máy tính này. Chi tiết đã được lưu trong nhật ký ứng dụng; vui lòng gửi qua Phản hồi để chúng tôi khắc phục.',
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
