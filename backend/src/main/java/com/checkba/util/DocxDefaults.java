// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFonts;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;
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

    /** 10.5 pt (五号), the size the editor's toolbar shows for such a document. */
    public static final int HALF_POINTS = 21;

    private DocxDefaults() {
    }

    /** Adds the default size, and the Latin font the editor already used for these files. */
    public static XWPFDocument apply(XWPFDocument doc) {
        CTStyles styles = CTStyles.Factory.newInstance();
        CTRPr rPr = styles.addNewDocDefaults().addNewRPrDefault().addNewRPr();
        CTFonts fonts = rPr.addNewRFonts();
        fonts.setAscii("Calibri");
        fonts.setHAnsi("Calibri");
        BigInteger size = BigInteger.valueOf(HALF_POINTS);
        rPr.addNewSz().setVal(size);
        rPr.addNewSzCs().setVal(size);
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
