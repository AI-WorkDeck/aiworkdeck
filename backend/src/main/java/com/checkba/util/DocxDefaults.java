// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import com.checkba.service.LangText;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFonts;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPrGeneral;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSpacing;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STLineSpacingRule;
import org.openxmlformats.schemas.officeDocument.x2006.sharedTypes.STOnOff1;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyles;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType;

import java.math.BigInteger;

/**
 * Document defaults for every .docx we build from {@code new XWPFDocument()} (dev-board#2357).
 * POI writes no styles part. Without one the editor draws Chinese at 10.5 pt and Latin at 11 pt, and
 * its first save has room for one size only, so the Chinese text came back at 11 and pages moved.
 */
public final class DocxDefaults {

    /** 10.5 pt (五号): Chinese interface. */
    public static final int HALF_POINTS_ZH = 21;
    /** The East Asian font the editor shows and saves for a new document. */
    public static final String EAST_ASIA_FONT = "Noto Serif SC";
    /** 11 pt: every other interface language. */
    public static final int HALF_POINTS_OTHER = 22;

    private DocxDefaults() {
    }

    /**
     * Default size of a new document for an interface language: Chinese (zh-CN, zh-TW) 10.5 pt,
     * everything else 11 pt. Null/blank means the app default language, which is zh-CN.
     */
    public static int halfPointsFor(String localeCode) {
        AppLocale locale = localeCode == null || localeCode.isBlank()
                ? AppLocale.fromCode(null)
                : AppLocale.resolve(localeCode);
        return locale != null && locale.isChinese() ? HALF_POINTS_ZH : HALF_POINTS_OTHER;
    }

    /** {@link #apply(XWPFDocument, String)} with the current interface language. */
    public static XWPFDocument apply(XWPFDocument doc) {
        return apply(doc, LangText.localeCode());
    }

    /** Adds the default size for the interface language, and the Latin font the editor already used. */
    public static XWPFDocument apply(XWPFDocument doc, String localeCode) {
        CTStyles styles = CTStyles.Factory.newInstance();
        CTRPr rPr = styles.addNewDocDefaults().addNewRPrDefault().addNewRPr();
        CTFonts fonts = rPr.addNewRFonts();
        fonts.setAscii("Calibri");
        fonts.setHAnsi("Calibri");
        // 中文字体写明编辑器显示并存盘的那个：不写的话 Word 自己挑（Mac 上是微软雅黑，行高更大），第一次保存后
        // 文件里多出这个字体名，Word 里的页数随之变化。
        fonts.setEastAsia(EAST_ASIA_FONT);
        BigInteger size = BigInteger.valueOf(halfPointsFor(localeCode));
        rPr.addNewSz().setVal(size);
        rPr.addNewSzCs().setVal(size);
        // 段落缺省写明编辑器的显示值（单倍行距、段前段后 0、不开孤行控制）：不写的话 Word 用自己的
        // 段后 8 磅、1.16 倍行距，第一次保存后 Word 里的页数会变。
        CTPPrGeneral pPr = styles.getDocDefaults().addNewPPrDefault().addNewPPr();
        pPr.addNewWidowControl().setVal(STOnOff1.OFF);
        CTSpacing spacing = pPr.addNewSpacing();
        spacing.setBefore(BigInteger.ZERO);
        spacing.setAfter(BigInteger.ZERO);
        spacing.setLine(BigInteger.valueOf(240));
        spacing.setLineRule(STLineSpacingRule.AUTO);
        CTStyle normal = styles.addNewStyle();
        normal.setType(STStyleType.PARAGRAPH);
        normal.setDefault(true);
        normal.setStyleId("Normal");
        normal.addNewName().setVal("Normal");
        normal.addNewQFormat();
        doc.createStyles().setStyles(styles);
        return doc;
    }
}
