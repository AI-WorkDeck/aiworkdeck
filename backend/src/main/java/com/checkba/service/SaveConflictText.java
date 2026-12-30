// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import java.util.Map;

/** Texts for a save refused because the file changed on disk (dev-board#2775), in all 20 app languages. */
public final class SaveConflictText {
    private SaveConflictText() {}

    /** Goes into the copy's file name: "contract (my changes).docx". */
    static final Map<String, String> COPY_LABEL = LangText.table(Map.ofEntries(
            Map.entry("zh-CN", "我的修改"),
            Map.entry("zh-TW", "我的修改"),
            Map.entry("en-US", "my changes"),
            Map.entry("ja-JP", "自分の変更"),
            Map.entry("ko-KR", "내 변경 내용"),
            Map.entry("th-TH", "การแก้ไขของฉัน"),
            Map.entry("ms-MY", "perubahan saya"),
            Map.entry("id-ID", "perubahan saya"),
            Map.entry("vi-VN", "thay đổi của tôi"),
            Map.entry("fr-FR", "mes modifications"),
            Map.entry("de-DE", "meine Änderungen"),
            Map.entry("es-ES", "mis cambios"),
            Map.entry("pt-BR", "minhas alterações"),
            Map.entry("it-IT", "mie modifiche"),
            Map.entry("ru-RU", "мои изменения"),
            Map.entry("el-GR", "οι αλλαγές μου"),
            Map.entry("tr-TR", "değişikliklerim"),
            Map.entry("nl-NL", "mijn wijzigingen"),
            Map.entry("hi-IN", "मेरे बदलाव"),
            Map.entry("ar-SA", "تعديلاتي")));

    static final Map<String, String> KEPT_AS_COPY = LangText.table(Map.ofEntries(
            Map.entry("zh-CN", "文件已在别处更新，没有覆盖。你的修改已另存为一份副本。"),
            Map.entry("zh-TW", "檔案已在別處更新，沒有覆寫。你的修改已另存為一份副本。"),
            Map.entry("en-US", "The file was updated elsewhere and was not overwritten. Your changes were saved as a copy."),
            Map.entry("ja-JP", "ファイルは別の場所で更新されたため、上書きしませんでした。変更内容はコピーとして保存しました。"),
            Map.entry("ko-KR", "파일이 다른 곳에서 업데이트되어 덮어쓰지 않았습니다. 변경 내용은 사본으로 저장했습니다."),
            Map.entry("th-TH", "ไฟล์ถูกอัปเดตจากที่อื่นจึงไม่ได้เขียนทับ การแก้ไขของคุณถูกบันทึกเป็นสำเนา"),
            Map.entry("ms-MY", "Fail telah dikemas kini di tempat lain dan tidak ditulis ganti. Perubahan anda disimpan sebagai salinan."),
            Map.entry("id-ID", "File telah diperbarui di tempat lain dan tidak ditimpa. Perubahan Anda disimpan sebagai salinan."),
            Map.entry("vi-VN", "Tệp đã được cập nhật ở nơi khác nên không bị ghi đè. Thay đổi của bạn đã được lưu thành một bản sao."),
            Map.entry("fr-FR", "Le fichier a été mis à jour ailleurs et n'a pas été écrasé. Vos modifications ont été enregistrées dans une copie."),
            Map.entry("de-DE", "Die Datei wurde an anderer Stelle aktualisiert und nicht überschrieben. Ihre Änderungen wurden als Kopie gespeichert."),
            Map.entry("es-ES", "El archivo se actualizó en otro lugar y no se sobrescribió. Sus cambios se guardaron como una copia."),
            Map.entry("pt-BR", "O arquivo foi atualizado em outro lugar e não foi substituído. Suas alterações foram salvas como uma cópia."),
            Map.entry("it-IT", "Il file è stato aggiornato altrove e non è stato sovrascritto. Le tue modifiche sono state salvate in una copia."),
            Map.entry("ru-RU", "Файл был обновлён в другом месте и не был перезаписан. Ваши изменения сохранены в копии."),
            Map.entry("el-GR", "Το αρχείο ενημερώθηκε αλλού και δεν αντικαταστάθηκε. Οι αλλαγές σας αποθηκεύτηκαν ως αντίγραφο."),
            Map.entry("tr-TR", "Dosya başka bir yerde güncellendiği için üzerine yazılmadı. Değişiklikleriniz bir kopya olarak kaydedildi."),
            Map.entry("nl-NL", "Het bestand is elders bijgewerkt en niet overschreven. Uw wijzigingen zijn als kopie opgeslagen."),
            Map.entry("hi-IN", "फ़ाइल कहीं और अपडेट हुई थी, इसलिए उसे ओवरराइट नहीं किया गया। आपके बदलाव एक कॉपी के रूप में सहेजे गए।"),
            Map.entry("ar-SA", "تم تحديث الملف في مكان آخر ولم تتم الكتابة فوقه. حُفظت تعديلاتك في نسخة.")));

    static final Map<String, String> NOT_KEPT = LangText.table(Map.ofEntries(
            Map.entry("zh-CN", "文件已在别处更新，没有覆盖。你的修改还没有保存，请另存为一份副本。"),
            Map.entry("zh-TW", "檔案已在別處更新，沒有覆寫。你的修改尚未儲存，請另存為一份副本。"),
            Map.entry("en-US", "The file was updated elsewhere and was not overwritten. Your changes are not saved yet; save them as a copy."),
            Map.entry("ja-JP", "ファイルは別の場所で更新されたため、上書きしませんでした。変更内容はまだ保存されていません。コピーとして保存してください。"),
            Map.entry("ko-KR", "파일이 다른 곳에서 업데이트되어 덮어쓰지 않았습니다. 변경 내용은 아직 저장되지 않았으니 사본으로 저장하세요."),
            Map.entry("th-TH", "ไฟล์ถูกอัปเดตจากที่อื่นจึงไม่ได้เขียนทับ การแก้ไขของคุณยังไม่ได้บันทึก โปรดบันทึกเป็นสำเนา"),
            Map.entry("ms-MY", "Fail telah dikemas kini di tempat lain dan tidak ditulis ganti. Perubahan anda belum disimpan; simpan sebagai salinan."),
            Map.entry("id-ID", "File telah diperbarui di tempat lain dan tidak ditimpa. Perubahan Anda belum disimpan; simpan sebagai salinan."),
            Map.entry("vi-VN", "Tệp đã được cập nhật ở nơi khác nên không bị ghi đè. Thay đổi của bạn chưa được lưu; hãy lưu thành một bản sao."),
            Map.entry("fr-FR", "Le fichier a été mis à jour ailleurs et n'a pas été écrasé. Vos modifications ne sont pas encore enregistrées ; enregistrez-les dans une copie."),
            Map.entry("de-DE", "Die Datei wurde an anderer Stelle aktualisiert und nicht überschrieben. Ihre Änderungen sind noch nicht gespeichert; speichern Sie sie als Kopie."),
            Map.entry("es-ES", "El archivo se actualizó en otro lugar y no se sobrescribió. Sus cambios aún no se han guardado; guárdelos como una copia."),
            Map.entry("pt-BR", "O arquivo foi atualizado em outro lugar e não foi substituído. Suas alterações ainda não foram salvas; salve-as como uma cópia."),
            Map.entry("it-IT", "Il file è stato aggiornato altrove e non è stato sovrascritto. Le tue modifiche non sono ancora salvate; salvale in una copia."),
            Map.entry("ru-RU", "Файл был обновлён в другом месте и не был перезаписан. Ваши изменения ещё не сохранены; сохраните их как копию."),
            Map.entry("el-GR", "Το αρχείο ενημερώθηκε αλλού και δεν αντικαταστάθηκε. Οι αλλαγές σας δεν έχουν αποθηκευτεί ακόμη· αποθηκεύστε τις ως αντίγραφο."),
            Map.entry("tr-TR", "Dosya başka bir yerde güncellendiği için üzerine yazılmadı. Değişiklikleriniz henüz kaydedilmedi; bunları bir kopya olarak kaydedin."),
            Map.entry("nl-NL", "Het bestand is elders bijgewerkt en niet overschreven. Uw wijzigingen zijn nog niet opgeslagen; sla ze op als kopie."),
            Map.entry("hi-IN", "फ़ाइल कहीं और अपडेट हुई थी, इसलिए उसे ओवरराइट नहीं किया गया। आपके बदलाव अभी सहेजे नहीं गए हैं; उन्हें कॉपी के रूप में सहेजें।"),
            Map.entry("ar-SA", "تم تحديث الملف في مكان آخر ولم تتم الكتابة فوقه. لم تُحفظ تعديلاتك بعد؛ احفظها في نسخة.")));

    /** "contract.docx" -> "contract (my changes).docx"; the RENAME policy adds " (n)" if that name is taken. */
    static String copyName(String name) {
        String label = LangText.of(COPY_LABEL);
        if (name == null || name.isBlank()) return label;
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + " (" + label + ")" + name.substring(dot) : name + " (" + label + ")";
    }

    static String keptAsCopy() { return LangText.of(KEPT_AS_COPY); }

    static String notKept() { return LangText.of(NOT_KEPT); }
}
