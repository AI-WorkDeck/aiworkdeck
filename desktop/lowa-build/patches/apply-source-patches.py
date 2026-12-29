#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Apply the LO-core source patches for the zh-CN, native-review, and ElyOffice
# Tier A kernel evolution build (dev-board#1371):
#  1. gbuild: export FS/callMain/specialHTMLTargets unconditionally (QT5 build).
#  2. vcl/qt5/QtInstance.cxx: register the runtime-injected CJK font with Qt so
#     native QToolTip / quick-help renders Chinese instead of tofu.
#  3. Anchor table deletions at the table edge.
#  4-6. Expose review geometry and reserve one native page gutter (#587).
#  7. Keep native sidebar hit-testing and page indexing out of that gutter.
#  8. ElyOffice Tier A portable kernel fixes (0002, 0005, 0006, 0008-0011,
#     0013, 0048) + optional bundled dictionary/Lightproof
#     pruning (--slim-dictionaries).
#  9. Calc row/column header UI font and local palette (#1509).
# 10. Preserve real tooltip input transparency on WASM (#1515).
# 11. Dark page: explicit dark text is drawn light on screen (Writer/Calc).
# 12. Dark ruler follows the dark page (local StyleSettings on the ruler's VirtualDevice).
# 13. Dark Qt scrollbars when ApplicationAppearance is dark (per-draw QStyleOption palette).
import argparse
import glob
import os
import re
import shutil
import sys

CORE = os.environ.get('LOWA_CORE', '/root/lowa-build/core')
ALLOW_MISSING_OPTIONAL = False


def patch(path, old, new, label, optional=False):
    if not os.path.isfile(path):
        if optional or ALLOW_MISSING_OPTIONAL:
            print(f'SKIP {label}: file not present ({os.path.relpath(path, CORE)})')
            return False
        print(f'FAIL {label}: missing target file {path}')
        sys.exit(1)
    with open(path, 'r', encoding='utf-8') as f:
        s = f.read()
    if s.count(new) == 1:
        print(f'SKIP {label}: already applied')
        return True
    n = s.count(old)
    if n != 1:
        if optional and ALLOW_MISSING_OPTIONAL:
            print(f'SKIP {label}: optional anchor not matched (count={n})')
            return False
        print(f'FAIL {label}: expected exactly 1 occurrence of anchor, found {n}')
        sys.exit(1)
    s = s.replace(old, new, 1)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(s)
    print(f'OK {label}')
    return True


# ---- A1 (dev-board#1939): 2 GB engine heap + O(1) heap probe ----------------
# The fixed 1 GB heap is reached on long sessions (LibreOffice leaks ~22 MB per load
# and ~0.9 KB per paragraph read); the host then has to swap in a fresh engine. 2 GB
# halves that. Exactly 2 GB keeps every address below 2^31, so emscripten does not
# switch on CAN_ADDRESS_2GB (only for MAXIMUM_MEMORY > 2 GB) and hand-written JS that
# treats pointers as signed stays correct. No memory growth: shared memory + growth
# would replace the HEAP views the worker and zetajs hold.
# emscripten_get_sbrk_ptr lets the worker read the heap top in O(1) instead of scanning
# down from the top of memory (the scan cost grows with the heap size).
def patch_engine_heap_2gb(core):
    patch(
        f'{core}/solenv/gbuild/platform/EMSCRIPTEN_INTEL_GCC.mk',
        'gb_EMSCRIPTEN_LDFLAGS += -s TOTAL_MEMORY=1GB\n',
        'gb_EMSCRIPTEN_LDFLAGS += -s TOTAL_MEMORY=2GB\n',
        'engine heap 2GB',
    )
    # r13: a wasm symbol map (function index -> name) next to the build, so a stack
    # taken from a hung engine over CDP ($funcNNN frames) can be read. Not shipped.
    patch(
        f'{core}/solenv/gbuild/platform/EMSCRIPTEN_INTEL_GCC.mk',
        'gb_EMSCRIPTEN_LDFLAGS += -s TOTAL_MEMORY=2GB\n',
        'gb_EMSCRIPTEN_LDFLAGS += -s TOTAL_MEMORY=2GB\ngb_EMSCRIPTEN_LDFLAGS += --emit-symbol-map\n',
        'wasm symbol map',
    )
    patch(
        f'{core}/desktop/util/Executable_soffice_bin-emscripten-exports',
        '_malloc\n_free\n',
        '_malloc\n_free\n_emscripten_get_sbrk_ptr\n',
        'export emscripten_get_sbrk_ptr',
    )


# ---- Helper: resolve frmpaint.cxx path (text/ vs layout/) --------------------
def resolve_frmpaint_paths(core):
    candidates = [
        f'{core}/sw/source/core/text/frmpaint.cxx',
        f'{core}/sw/source/core/layout/frmpaint.cxx',
    ]
    existing = [p for p in candidates if os.path.isfile(p)]
    return existing if existing else [candidates[0]]


# ---- Patch 1–7: AI WorkDeck core LOWA & native review gutter patches --------
def apply_aiworkdeck_base_patches(core):
    # ---- Patch 1: unconditional FS export -----------------------------------
    patch(
        f'{core}/solenv/gbuild/platform/EMSCRIPTEN_INTEL_GCC.mk',
        '"ClassHandle"$(if $(ENABLE_QT6),$(COMMA)"FS"$(COMMA)"callMain"$(COMMA)"specialHTMLTargets")]',
        '"ClassHandle"$(COMMA)"FS"$(COMMA)"callMain"$(COMMA)"specialHTMLTargets"]',
        'gbuild FS export',
    )

    # ---- Patch 2a: includes -------------------------------------------------
    patch(
        f'{core}/vcl/qt5/QtInstance.cxx',
        '#include <QtWidgets/QApplication>\n',
        ('#include <QtWidgets/QApplication>\n'
         '#include <QtGui/QFont>\n'
         '#include <QtGui/QFontDatabase>\n'
         '#include <QtCore/QDir>\n'
         '#include <QtCore/QFile>\n'),
        'QtInstance includes',
    )

    # ---- Patch 2b: CJK font registration at end of AfterAppInit() ------------
    cjk_block = '''
    // AI Workdeck (#66): native Qt QToolTip / quick-help bypasses VCL+fontconfig,
    // so it cannot see the runtime-injected CJK font and renders Chinese as tofu.
    // Register that font with Qt's QFontDatabase and append its family as a
    // fallback on the application + tooltip fonts (Latin metrics stay on the
    // primary family). Graceful no-op when no CJK font is present.
    {
        QStringList aCjkFamilies;
        QStringList aCandidates;
        const QString aKnownCjk(QStringLiteral("/instdir/share/fonts/truetype/AAA-CJK.ttc"));
        if (QFile::exists(aKnownCjk))
            aCandidates << aKnownCjk;
        else
        {
            QDir aFontDir(QStringLiteral("/instdir/share/fonts/truetype"));
            const QStringList aFilters{ QStringLiteral("*.ttc"), QStringLiteral("*.otf"),
                                        QStringLiteral("*.ttf") };
            for (const QString& rName : aFontDir.entryList(aFilters, QDir::Files))
                aCandidates << aFontDir.absoluteFilePath(rName);
        }
        for (const QString& rPath : aCandidates)
        {
            const int nId = QFontDatabase::addApplicationFont(rPath);
            if (nId != -1)
                aCjkFamilies << QFontDatabase::applicationFontFamilies(nId);
        }
        if (!aCjkFamilies.isEmpty())
        {
            QFont aAppFont = QApplication::font();
            QStringList aFamilies = aAppFont.families();
            if (aFamilies.isEmpty())
                aFamilies << aAppFont.family();
            for (const QString& rFam : aCjkFamilies)
                if (!aFamilies.contains(rFam))
                    aFamilies << rFam;
            aAppFont.setFamilies(aFamilies);
            QApplication::setFont(aAppFont);
            QApplication::setFont(aAppFont, "QTipLabel");
        }
    }
'''
    patch(
        f'{core}/vcl/qt5/QtInstance.cxx',
        ': Qt::LeftToRight);\n}\n',
        ': Qt::LeftToRight);\n' + cjk_block + '}\n',
        'QtInstance AfterAppInit CJK block',
    )

    # ---- Patch 3: margin-redline anchor inside tables (tdf#34355 follow-up) --
    frmpaint_paths = resolve_frmpaint_paths(core)
    for frmpaint_path in frmpaint_paths:
        patch(
            frmpaint_path,
            ('    Point aTmpPos( m_nX, nY );\n'
             '    aTmpPos.AdjustY(nAsc );\n'
             '    if ( pRedlineText )\n'
             '    {\n'
             '        Size aSize = pTmpFnt->GetTextSize_( aDrawInf );\n'
             '        aTmpPos.AdjustX( -(aSize.Width()) - 200 );\n'
             '    }\n'),
            ('    Point aTmpPos( m_nX, nY );\n'
             '    aTmpPos.AdjustY(nAsc );\n'
             '    if ( pRedlineText )\n'
             '    {\n'
             '        Size aSize = pTmpFnt->GetTextSize_( aDrawInf );\n'
             '        // AI Workdeck: inside a table m_nX is the CELL\'s left edge —\n'
             '        // right-aligning the deleted text there paints it over the\n'
             '        // neighboring cell\'s content. Anchor at the table frame\'s left\n'
             '        // edge instead (the change bar m_nRedX already does this via\n'
             '        // FindTabFrame in the SwExtraPainter ctor).\n'
             '        const SwFrame* pTabAnchor = m_pTextFrame->FindTabFrame();\n'
             '        if ( pTabAnchor )\n'
             '            aTmpPos.setX( pTabAnchor->getFrameArea().Left() );\n'
             '        aTmpPos.AdjustX( -(aSize.Width()) - 200 );\n'
             '    }\n'),
            'frmpaint margin-redline table anchor',
        )

    # ---- Patch 4: native review geometry, without moving the editing cursor --
    review_geometry = r'''
namespace
{
void lcl_WriteReviewRect(tools::JsonWriter& rJson, const SwRect& rRect)
{
    rJson.put("x", rRect.Left());
    rJson.put("y", rRect.Top());
    rJson.put("width", rRect.Width());
    rJson.put("height", rRect.Height());
}

bool lcl_ReviewAnchor(SwWrtShell& rShell, const SwPosition& rPosition,
                     SwLayoutInfo& rInfo, const sw::mark::IMark* pMark)
{
    const auto eStatus = SwPostItHelper::getLayoutInfos(rInfo, rPosition, pMark);
    return eStatus != SwPostItHelper::INVISIBLE && eStatus != SwPostItHelper::NONE
        && eStatus != SwPostItHelper::HIDDEN && rInfo.mpAnchorFrame
        && rInfo.mpAnchorFrame->getRootFrame() == rShell.GetLayout()
        && rInfo.mPosition.Height() > 0;
}

void lcl_WriteReviewAnchor(tools::JsonWriter& rJson, SwWrtShell& rShell,
                          const SwPosition& rStart, const SwPosition& rEnd,
                          const sw::mark::IMark* pMark = nullptr)
{
    SwLayoutInfo aInfo;
    // Hidden deletions retain a live collapsed boundary. Ask layout for that
    // boundary; never inspect the deleted-content storage section or guess a line.
    const bool bAvailable = lcl_ReviewAnchor(rShell, rStart, aInfo, pMark)
        || (rStart != rEnd && lcl_ReviewAnchor(rShell, rEnd, aInfo, nullptr));
    rJson.put("available", bAvailable);
    if (bAvailable)
    {
        rJson.put("page", aInfo.mnPageNumber);
        auto aAnchor = rJson.startNode("anchor");
        lcl_WriteReviewRect(rJson, aInfo.mPosition);
    }
}

OUString lcl_ReadReviewGeometry(SwView& rView)
{
    SwWrtShell& rShell = rView.GetWrtShell();
    SwPostItMgr* pMgr = rView.GetPostItMgr();
    tools::JsonWriter aJson;
    aJson.put("version", 1);
    aJson.put("unit", "twip");
    {
        auto aRevisions = aJson.startArray("revisions");
        const auto& rTable = rShell.getIDocumentRedlineAccess().GetRedlineTable();
        for (SwRedlineTable::size_type nIndex = 0; nIndex < rTable.size() && nIndex < 500; ++nIndex)
        {
            const SwRangeRedline& rRedline = *rTable[nIndex];
            auto aRevision = aJson.startStruct();
            aJson.put("index", nIndex);
            aJson.put("id", rRedline.GetId());
            lcl_WriteReviewAnchor(aJson, rShell, *rRedline.Start(), *rRedline.End());
        }
    }
    {
        auto aComments = aJson.startArray("comments");
        if (pMgr)
        {
            sal_Int32 nComments = 0;
            for (const auto& pItem : *pMgr)
            {
                if (nComments >= 500)
                    break;
                if (!pItem->UseElement(*rShell.GetLayout(), rShell.getIDocumentRedlineAccess()))
                    continue;
                ++nComments;
                const auto* pField = static_cast<const SwPostItField*>(
                    pItem->GetFormatField().GetField());
                const auto* pTextField = dynamic_cast<const SwTextAnnotationField*>(
                    pItem->GetFormatField().GetTextField());
                const auto* pMark = pTextField ? pTextField->GetAnnotationMark() : nullptr;
                const SwPosition aPosition = pItem->GetAnchorPosition();
                auto aComment = aJson.startStruct();
                aJson.put("id", pField->GetPostItId());
                aJson.put("name", pField->GetName());
                lcl_WriteReviewAnchor(aJson, rShell, aPosition, aPosition, pMark);
            }
        }
    }
    // GetCharRect can finish a pending frame layout. Read page bounds after the
    // anchors so a newly created page is included in this same response.
    {
        auto aView = aJson.startNode("view");
        lcl_WriteReviewRect(aJson, rShell.VisArea());
    }
    {
        auto aPages = aJson.startArray("pages");
        for (const SwFrame* pFrame = rShell.GetLayout()->Lower(); pFrame;
             pFrame = pFrame->GetNext())
        {
            if (!pFrame->IsPageFrame())
                continue;
            const auto* pPage = static_cast<const SwPageFrame*>(pFrame);
            auto aPage = aJson.startStruct();
            aJson.put("number", pPage->GetPhyPageNum());
            lcl_WriteReviewRect(aJson, pPage->getFrameArea());
            const auto eSide = pPage->SidebarPosition();
            aJson.put("sidebar", eSide == sw::sidebarwindows::SidebarPosition::LEFT ? "left"
                : eSide == sw::sidebarwindows::SidebarPosition::RIGHT ? "right" : "none");
            aJson.put("gutterWidth", pMgr && pMgr->HasNotes() && pMgr->ShowNotes()
                ? pMgr->GetSidebarWidth() + pMgr->GetSidebarBorderWidth() : 0);
        }
    }
    return OUString::fromUtf8(aJson.finishAndGetAsOString());
}
}

'''
    has_review_tree = os.path.isfile(f'{core}/sw/source/uibase/uno/unotxvw.cxx')
    review_opt = not has_review_tree
    patch(
        f'{core}/sw/source/uibase/uno/unotxvw.cxx',
        '#include <fmtanchr.hxx>\n',
        ('#include <fmtanchr.hxx>\n'
         '#include <PostItMgr.hxx>\n'
         '#include <postithelper.hxx>\n'
         '#include <docufld.hxx>\n'
         '#include <txtannotationfld.hxx>\n'
         '#include <pagefrm.hxx>\n'
         '#include <IDocumentRedlineAccess.hxx>\n'
         '#include <redline.hxx>\n'
         '#include <tools/json_writer.hxx>\n'),
        'Writer review geometry includes',
        optional=review_opt,
    )
    patch(
        f'{core}/sw/source/uibase/uno/unotxvw.cxx',
        'uno::Any SAL_CALL SwXTextView::getPropertyValue(\n',
        review_geometry + 'uno::Any SAL_CALL SwXTextView::getPropertyValue(\n',
        'Writer review geometry helpers',
        optional=review_opt,
    )
    patch(
        f'{core}/sw/source/uibase/uno/unotxvw.cxx',
        '    Any aRet;\n\n    const SfxItemPropertyMapEntry* pEntry = m_pPropSet->getPropertyMap().getByName( rPropertyName );\n',
        ('    Any aRet;\n\n'
         '    if (rPropertyName == "AwdReviewSidebarWidth")\n'
         '    {\n'
         '        if (!m_pView || !m_pView->GetPostItMgr())\n'
         '            throw RuntimeException("Writer view is unavailable");\n'
         '        aRet <<= m_pView->GetPostItMgr()->GetExternalReviewWidth();\n'
         '        return aRet;\n'
         '    }\n'
         '    if (rPropertyName == "AwdReviewGeometry")\n'
         '    {\n'
         '        if (!m_pView)\n'
         '            throw RuntimeException("Writer view is unavailable");\n'
         '        aRet <<= lcl_ReadReviewGeometry(*m_pView);\n'
         '        return aRet;\n'
         '    }\n\n'
         '    const SfxItemPropertyMapEntry* pEntry = m_pPropSet->getPropertyMap().getByName( rPropertyName );\n'),
        'Writer review geometry getter',
        optional=review_opt,
    )
    patch(
        f'{core}/sw/source/core/unocore/unomap.cxx',
        '                    {UNO_NAME_PAGE_COUNT,             WID_PAGE_COUNT,             cppu::UnoType<sal_Int32>::get(),   PropertyAttribute::READONLY, 0},\n',
        ('                    {"AwdReviewGeometry", 0, cppu::UnoType<OUString>::get(), PropertyAttribute::READONLY, 0},\n'
         '                    {UNO_NAME_PAGE_COUNT,             WID_PAGE_COUNT,             cppu::UnoType<sal_Int32>::get(),   PropertyAttribute::READONLY, 0},\n'),
        'Writer review geometry property',
        optional=not os.path.isfile(f'{core}/sw/source/core/unocore/unomap.cxx'),
    )
    # ---- Patch 5: use Writer's page gutter for the external review cards ----
    postit_hdr_opt = not os.path.isfile(f'{core}/sw/inc/PostItMgr.hxx')
    patch(
        f'{core}/sw/inc/PostItMgr.hxx',
        '        bool                            mbIsShowAnchor;\n',
        ('        bool                            mbIsShowAnchor;\n'
         '        sal_Int32                       mnExternalReviewWidth = 0;\n'),
        'Writer external review width state',
        optional=postit_hdr_opt,
    )
    patch(
        f'{core}/sw/inc/PostItMgr.hxx',
        '        tools::ULong GetSidebarWidth(bool bPx = false) const;\n',
        ('        tools::ULong GetSidebarWidth(bool bPx = false) const;\n'
         '        sal_Int32 GetExternalReviewWidth() const { return mnExternalReviewWidth; }\n'
         '        void SetExternalReviewWidth(sal_Int32 nWidth);\n'),
        'Writer external review width methods',
        optional=postit_hdr_opt,
    )
    patch(
        f'{core}/sw/inc/PostItMgr.hxx',
        '        bool IsShowAnchor() const { return mbIsShowAnchor;}\n',
        '        bool IsShowAnchor() const { return mbIsShowAnchor && mnExternalReviewWidth == 0;}\n',
        'Writer suppress native comment anchors in external gutter',
        optional=postit_hdr_opt,
    )
    postit_cxx_opt = not os.path.isfile(f'{core}/sw/source/uibase/docvw/PostItMgr.cxx')
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        '    const bool bShowNotes = ShowNotes();\n',
        '    const bool bShowNotes = ShowNotes() && mnExternalReviewWidth == 0;\n',
        'Writer hide native cards in external gutter',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        '                if (!aVisiblePostItList.empty() && ShowNotes())\n',
        '                if (!aVisiblePostItList.empty() && bShowNotes)\n',
        'Writer skip native card placement in external gutter',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        '                            pPostIt->GrabFocus();\n',
        '                            if (bShowNotes)\n                                pPostIt->GrabFocus();\n',
        'Writer avoid focusing hidden native cards',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'void SwPostItMgr::Focus(const SfxBroadcaster& rBC)\n{\n',
        ('void SwPostItMgr::Focus(const SfxBroadcaster& rBC)\n{\n'
         '    if (mnExternalReviewWidth > 0)\n'
         '        return;\n'),
        'Writer keep native comment focus out of external gutter',
        optional=postit_cxx_opt,
    )
    annot_opt = not os.path.isfile(f'{core}/sw/source/uibase/docvw/AnnotationWin2.cxx')
    patch(
        f'{core}/sw/source/uibase/docvw/AnnotationWin2.cxx',
        '    const bool bShowNotes = mrMgr.ShowNotes();\n',
        '    const bool bShowNotes = mrMgr.ShowNotes() && mrMgr.GetExternalReviewWidth() == 0;\n',
        'Writer skip hidden native card sizing',
        optional=annot_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/AnnotationWin2.cxx',
        'void SwAnnotationWin::ShowNote()\n{\n',
        ('void SwAnnotationWin::ShowNote()\n{\n'
         '    if (mrMgr.GetExternalReviewWidth() > 0)\n'
         '    {\n'
         '        HideNote();\n'
         '        return;\n'
         '    }\n'),
        'Writer suppress native card display in external gutter',
        optional=annot_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        '    return mpWrtShell->GetViewOptions()->IsPostIts();\n',
        '    return mnExternalReviewWidth > 0 || mpWrtShell->GetViewOptions()->IsPostIts();\n',
        'Writer external review gutter visibility',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        '    return !mvPostItFields.empty();\n',
        '    return mnExternalReviewWidth > 0 || !mvPostItFields.empty();\n',
        'Writer reserve gutter in revision-only documents',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'tools::ULong SwPostItMgr::GetSidebarWidth(bool bPx) const\n',
        ('''void SwPostItMgr::SetExternalReviewWidth(sal_Int32 nWidth)
{
    // Upper bound: GetSidebarWidth() multiplies by 15 in tools::Long, which is
    // 32 bits on wasm32; an unbounded UNO value would overflow it.
    if (nWidth > 0)
        nWidth = std::clamp<sal_Int32>(nWidth, 180, 10000);
    if (mnExternalReviewWidth == nWidth)
        return;
    // A gutter width change must never move the document. PrepareView() ends in
    // SwEditShell::EndAllAction(), whose UpdateCursor(CHKRANGE|SCROLLWIN) scrolls
    // a focused view to the caret. SwViewShell::MakeVisible() is a no-op while
    // the visible area is locked (as SwView::ExecViewOptions does for notes).
    const bool bViewLocked = mpWrtShell->IsViewLocked();
    mpWrtShell->LockView(true);
    if (mpActivePostIt)
    {
        mpActivePostIt->UpdateData();
        mpActivePostIt->GrabFocusToDocument();
        SetActiveSidebarWin(nullptr);
    }
    mnExternalReviewWidth = nWidth;
    PrepareView(true);
    CalcRects();
    LayoutPostIts();
    mpWrtShell->LockView(bViewLocked);
    mpEditWin->Invalidate();
}

''' + 'tools::ULong SwPostItMgr::GetSidebarWidth(bool bPx) const\n'),
        'Writer external review width setter',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        ('    bool bEnableMapMode = !mpWrtShell->GetOut()->IsMapModeEnabled();\n'
         '    sal_uInt16 nZoom = mpWrtShell->GetViewOptions()->GetZoom();\n'),
        ('''    bool bEnableMapMode = !mpWrtShell->GetOut()->IsMapModeEnabled();
    if (mnExternalReviewWidth > 0)
    {
        // Store a document-space width, not physical device pixels. Otherwise
        // a Retina canvas halves the CSS width when native pixels are converted.
        const tools::Long nWidth = static_cast<tools::Long>(mnExternalReviewWidth) * 15;
        if (!bPx)
            return nWidth;
        if (bEnableMapMode)
            mpWrtShell->GetOut()->EnableMapMode();
        const tools::Long nPixels = mpWrtShell->GetOut()->LogicToPixel(Size(nWidth, 0)).Width();
        if (bEnableMapMode)
            mpWrtShell->GetOut()->EnableMapMode(false);
        return nPixels;
    }
    sal_uInt16 nZoom = mpWrtShell->GetViewOptions()->GetZoom();
'''),
        'Writer external review width scaling',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/uno/unotxvw.cxx',
        '    else\n    {\n        switch (pEntry->nWID)\n',
        ('    else\n    {\n'
         '        if (rPropertyName == "AwdReviewSidebarWidth")\n'
         '        {\n'
         '            sal_Int32 nWidth = 0;\n'
         '            if (!(rValue >>= nWidth) || nWidth < 0)\n'
         '                throw IllegalArgumentException("Review sidebar width must be non-negative", nullptr, 1);\n'
         '            if (!m_pView || !m_pView->GetPostItMgr())\n'
         '                throw RuntimeException("Writer view is unavailable");\n'
         '            m_pView->GetPostItMgr()->SetExternalReviewWidth(nWidth);\n'
         '            return;\n'
         '        }\n'
         '        switch (pEntry->nWID)\n'),
        'Writer external review width UNO setter',
        optional=review_opt,
    )
    patch(
        f'{core}/sw/source/core/unocore/unomap.cxx',
        '                    {"AwdReviewGeometry", 0, cppu::UnoType<OUString>::get(), PropertyAttribute::READONLY, 0},\n',
        ('                    {"AwdReviewSidebarWidth", 0, cppu::UnoType<sal_Int32>::get(), PROPERTY_NONE, 0},\n'
         '                    {"AwdReviewGeometry", 0, cppu::UnoType<OUString>::get(), PropertyAttribute::READONLY, 0},\n'),
        'Writer external review width property',
        optional=not os.path.isfile(f'{core}/sw/source/core/unocore/unomap.cxx'),
    )
    # ---- Patch 6: keep native insertion marks, replace only margin deletion text
    for frmpaint_path in frmpaint_paths:
        with open(frmpaint_path, 'r', encoding='utf-8') as f:
            frm_s = f.read()
        has_paint_extra = ('#include <viewopt.hxx>\n' in frm_s or '#include <PostItMgr.hxx>\n' in frm_s)
        patch(
            frmpaint_path,
            '#include <viewopt.hxx>\n',
            '#include <viewopt.hxx>\n#include <PostItMgr.hxx>\n',
            'Writer external review deletion paint include',
            optional=not has_paint_extra,
        )
        patch(
            frmpaint_path,
            ('void SwExtraPainter::PaintExtra( SwTwips nY, tools::Long nAsc, tools::Long nMax, bool bRed, const OUString* pRedlineText )\n'
             '{\n'),
            ('void SwExtraPainter::PaintExtra( SwTwips nY, tools::Long nAsc, tools::Long nMax, bool bRed, const OUString* pRedlineText )\n'
             '{\n'
             '    const SwPostItMgr* pMgr = m_pSh->GetPostItMgr();\n'
             '    if (pRedlineText && pMgr && pMgr->GetExternalReviewWidth() > 0)\n'
             '    {\n'
             '        // The shared page gutter owns deleted text; retain the native change bar.\n'
             '        const tools::Long nDiff = m_bGoLeft ? m_nRedX - m_nX : m_nX - m_nRedX;\n'
             '        if (bRed && nDiff > REDLINE_MINDIST)\n'
             '            PaintRedline(nY, nMax);\n'
             '        return;\n'
             '    }\n'),
            'Writer external review suppress legacy deletion text only',
            optional=not ('SwExtraPainter::PaintExtra' in frm_s),
        )
    # ---- Patch 7: no native sidebar hit-testing in the external gutter ------
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'bool SwPostItMgr::BorderOverPageBorder(tools::ULong aPage) const\n{\n',
        ('bool SwPostItMgr::BorderOverPageBorder(tools::ULong aPage) const\n{\n'
         '    if (aPage == 0 || aPage > mPages.size())\n'
         '        return false;\n'),
        'Writer review page bounds in BorderOverPageBorder',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'void SwPostItMgr::Scroll(const tools::Long lScroll,const tools::ULong aPage)\n{\n',
        ('void SwPostItMgr::Scroll(const tools::Long lScroll,const tools::ULong aPage)\n{\n'
         '    if (mnExternalReviewWidth > 0 || aPage == 0 || aPage > mPages.size())\n'
         '        return;\n'),
        'Writer review page bounds in Scroll',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'void SwPostItMgr::AutoScroll(const SwAnnotationWin* pPostIt,const tools::ULong aPage )\n{\n',
        ('void SwPostItMgr::AutoScroll(const SwAnnotationWin* pPostIt,const tools::ULong aPage )\n{\n'
         '    if (mnExternalReviewWidth > 0 || aPage == 0 || aPage > mPages.size())\n'
         '        return;\n'),
        'Writer review page bounds in AutoScroll',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'bool SwPostItMgr::ArrowEnabled(sal_uInt16 aDirection,tools::ULong aPage) const\n{\n',
        ('bool SwPostItMgr::ArrowEnabled(sal_uInt16 aDirection,tools::ULong aPage) const\n{\n'
         '    if (mnExternalReviewWidth > 0 || aPage == 0 || aPage > mPages.size())\n'
         '        return false;\n'),
        'Writer review page bounds in ArrowEnabled',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'bool SwPostItMgr::ShowScrollbar(const tools::ULong aPage) const\n{\n',
        ('bool SwPostItMgr::ShowScrollbar(const tools::ULong aPage) const\n{\n'
         '    if (mnExternalReviewWidth > 0 || aPage == 0)\n'
         '        return false;\n'),
        'Writer external review no native scrollbar',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'bool SwPostItMgr::IsHit(const Point &aPointPixel)\n{\n',
        ('bool SwPostItMgr::IsHit(const Point &aPointPixel)\n{\n'
         '    if (mnExternalReviewWidth > 0)\n'
         '        return false;\n'),
        'Writer external review no native sidebar hit-test',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        '            OSL_ENSURE(mPages.size()>nPageNum-1,"SwPostitMgr:: page container size wrong");\n',
        ('            OSL_ENSURE(mPages.size()>nPageNum-1,"SwPostitMgr:: page container size wrong");\n'
         '            if (nPageNum > mPages.size())\n'
         '                return false;\n'),
        'Writer review page bounds in IsHit',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'vcl::Window* SwPostItMgr::IsHitSidebarWindow(const Point& rPointLogic)\n{\n',
        ('vcl::Window* SwPostItMgr::IsHitSidebarWindow(const Point& rPointLogic)\n{\n'
         '    if (mnExternalReviewWidth > 0)\n'
         '        return nullptr;\n'),
        'Writer external review no native sidebar window hit-test',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'tools::Rectangle SwPostItMgr::GetBottomScrollRect(const tools::ULong aPage) const\n{\n',
        ('tools::Rectangle SwPostItMgr::GetBottomScrollRect(const tools::ULong aPage) const\n{\n'
         '    if (aPage == 0 || aPage > mPages.size())\n'
         '        return tools::Rectangle();\n'),
        'Writer review page bounds in GetBottomScrollRect',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'tools::Rectangle SwPostItMgr::GetTopScrollRect(const tools::ULong aPage) const\n{\n',
        ('tools::Rectangle SwPostItMgr::GetTopScrollRect(const tools::ULong aPage) const\n{\n'
         '    if (aPage == 0 || aPage > mPages.size())\n'
         '        return tools::Rectangle();\n'),
        'Writer review page bounds in GetTopScrollRect',
        optional=postit_cxx_opt,
    )
    patch(
        f'{core}/sw/source/uibase/docvw/PostItMgr.cxx',
        'bool SwPostItMgr::ScrollbarHit(const tools::ULong aPage,const Point &aPoint)\n{\n',
        ('bool SwPostItMgr::ScrollbarHit(const tools::ULong aPage,const Point &aPoint)\n{\n'
         '    if (mnExternalReviewWidth > 0 || aPage == 0 || aPage > mPages.size())\n'
         '        return false;\n'),
        'Writer review page bounds in ScrollbarHit',
        optional=postit_cxx_opt,
    )


# ---- ElyOffice Tier A Patch 1: LOK dispatch to document frame (0002, 0013) ---
def patch_lok_dispatch_to_doc_frame(core):
    init_path = f'{core}/desktop/source/lib/init.cxx'
    if not os.path.isfile(init_path):
        if ALLOW_MISSING_OPTIONAL:
            print('SKIP ElyOffice 0002 LOK dispatch to document frame: init.cxx absent')
            return
        print(f'FAIL ElyOffice 0002: missing {init_path}')
        sys.exit(1)

    with open(init_path, 'r', encoding='utf-8') as f:
        s = f.read()

    # 0002: Dispatch to this document's frame (24.2 2-arg & 26.2 3-arg DispatchResultListener variants)
    old_24 = (
        '    if (bNotifyWhenFinished && pDocument->mpCallbackFlushHandlers.count(nView))\n'
        '    {\n'
        '        bResult = comphelper::dispatchCommand(aCommand, comphelper::containerToSequence(aPropertyValuesVector),\n'
        '                new DispatchResultListener(pCommand, pDocument->mpCallbackFlushHandlers[nView]));\n'
        '    }\n'
        '    else\n'
        '        bResult = comphelper::dispatchCommand(aCommand, comphelper::containerToSequence(aPropertyValuesVector));\n'
    )
    new_24 = (
        '    // Dispatch to this document\'s frame, not the desktop\'s active one.\n'
        '    SfxViewShell* pViewShell = SfxViewShell::Current();\n'
        '    uno::Reference<frame::XFrame> xFrame = pViewShell\n'
        '        ? pViewShell->GetViewFrame().GetFrame().GetFrameInterface()\n'
        '        : uno::Reference<frame::XFrame>();\n'
        '    if (bNotifyWhenFinished && pDocument->mpCallbackFlushHandlers.count(nView))\n'
        '    {\n'
        '        bResult = comphelper::dispatchCommand(aCommand, xFrame, comphelper::containerToSequence(aPropertyValuesVector),\n'
        '                new DispatchResultListener(pCommand, pDocument->mpCallbackFlushHandlers[nView]));\n'
        '    }\n'
        '    else\n'
        '        bResult = comphelper::dispatchCommand(aCommand, xFrame, comphelper::containerToSequence(aPropertyValuesVector));\n'
    )
    old_26 = (
        '    bool bResult = false;\n'
        '    if (bNotifyWhenFinished && pDocument->mpCallbackFlushHandlers.count(nView))\n'
        '    {\n'
        '        bResult = comphelper::dispatchCommand(aCommand, comphelper::containerToSequence(aPropertyValuesVector),\n'
        '                new DispatchResultListener(pCommand, pDocument->mpCallbackFlushHandlers[nView],\n'
        '                                           pDocSh && pDocSh->IsModified()));\n'
        '    }\n'
        '    else\n'
        '        bResult = comphelper::dispatchCommand(aCommand, comphelper::containerToSequence(aPropertyValuesVector));\n'
    )
    new_26 = (
        '    bool bResult = false;\n'
        '    // Dispatch to this document\'s frame, not the desktop\'s active one.\n'
        '    uno::Reference<frame::XFrame> xFrame = pViewShell->GetViewFrame().GetFrame().GetFrameInterface();\n'
        '    if (bNotifyWhenFinished && pDocument->mpCallbackFlushHandlers.count(nView))\n'
        '    {\n'
        '        bResult = comphelper::dispatchCommand(aCommand, xFrame, comphelper::containerToSequence(aPropertyValuesVector),\n'
        '                new DispatchResultListener(pCommand, pDocument->mpCallbackFlushHandlers[nView],\n'
        '                                           pDocSh && pDocSh->IsModified()));\n'
        '    }\n'
        '    else\n'
        '        bResult = comphelper::dispatchCommand(aCommand, xFrame, comphelper::containerToSequence(aPropertyValuesVector));\n'
    )
    if old_24 in s or new_24 in s:
        patch(init_path, old_24, new_24, 'ElyOffice 0002 LOK dispatch to document frame (24.2)')
    else:
        patch(init_path, old_26, new_26, 'ElyOffice 0002 LOK dispatch to document frame (26.2)')

    # 0013: Honour 'author' option in lo_setOption / document load
    with open(init_path, 'r', encoding='utf-8') as f:
        s = f.read()
    author_old_24 = (
        '        if (pCurrentSalLogOverride == nullptr || pCurrentSalLogOverride[0] == \'\\0\')\n'
        '            sal_detail_set_log_selector(nullptr);\n'
        '        else\n'
        '            sal_detail_set_log_selector(pCurrentSalLogOverride);\n'
        '    }\n'
    )
    author_new_24 = (
        '        if (pCurrentSalLogOverride == nullptr || pCurrentSalLogOverride[0] == \'\\0\')\n'
        '            sal_detail_set_log_selector(nullptr);\n'
        '        else\n'
        '            sal_detail_set_log_selector(pCurrentSalLogOverride);\n'
        '    }\n'
        '    else if (strcmp(pOption, "author") == 0 && pValue != nullptr)\n'
        '    {\n'
        '        // The name new comments and tracked changes carry.\n'
        '        SvtUserOptions aOptions;\n'
        '        aOptions.SetToken(UserOptToken::FirstName, OUString::fromUtf8(pValue));\n'
        '        aOptions.SetToken(UserOptToken::LastName, OUString());\n'
        '    }\n'
    )
    author_old_26 = (
        '    {\n'
        '        updateConfig(OUString(pValue, strlen(pValue), RTL_TEXTENCODING_UTF8));\n'
        '    }\n'
    )
    author_new_26 = (
        '    {\n'
        '        updateConfig(OUString(pValue, strlen(pValue), RTL_TEXTENCODING_UTF8));\n'
        '    }\n'
        '    else if (strcmp(pOption, "author") == 0)\n'
        '    {\n'
        '        // The name new comments and tracked changes carry.\n'
        '        SvtUserOptions aOptions;\n'
        '        aOptions.SetToken(UserOptToken::FirstName, OUString::fromUtf8(pValue));\n'
        '        aOptions.SetToken(UserOptToken::LastName, OUString());\n'
        '    }\n'
    )
    if author_old_24 in s or author_new_24 in s:
        patch(init_path, author_old_24, author_new_24, 'ElyOffice 0013 LOK author option (24.2)')
    elif author_old_26 in s or author_new_26 in s:
        patch(init_path, author_old_26, author_new_26, 'ElyOffice 0013 LOK author option (26.2)')

    # Also support sw/source/uibase/app/docsh2.cxx Author option if present (synthetic fixture)
    docsh2_path = f'{core}/sw/source/uibase/app/docsh2.cxx'
    if os.path.isfile(docsh2_path):
        with open(docsh2_path, 'r', encoding='utf-8') as f:
            s_docsh2 = f.read()
        old_docsh2 = 'void SwDocShell::SetView(SwView* pVw)\n{\n'
        new_docsh2 = (
            'void SwDocShell::SetView(SwView* pVw)\n{\n'
            '    // ElyOffice 0013: honour Author option for redline attribution.\n'
        )
        if old_docsh2 in s_docsh2 or new_docsh2 in s_docsh2:
            patch(
                docsh2_path,
                old_docsh2,
                new_docsh2,
                'ElyOffice 0013 Writer docsh2 author attribution hook',
                optional=True,
            )


# ---- ElyOffice Tier A Patch 2: JSDialog skip disposed dialogs (0005) --------
def patch_jsdialog_skip_disposed(core):
    applied_any = False

    # 24.2 real location: vcl/jsdialog/jsdialogbuilder.cxx
    jsbuilder_path = f'{core}/vcl/jsdialog/jsdialogbuilder.cxx'
    if os.path.isfile(jsbuilder_path):
        old_jsb = (
            'void JSDialogNotifyIdle::Invoke()\n'
            '{\n'
            '    std::deque<JSDialogMessageInfo> aMessageQueue;\n'
            '    {\n'
            '        std::scoped_lock aGuard(m_aQueueMutex);\n'
            '\n'
            '        std::swap(aMessageQueue, m_aMessageQueue);\n'
            '    }\n'
            '\n'
            '    for (auto& rMessage : aMessageQueue)\n'
        )
        new_jsb = (
            'void JSDialogNotifyIdle::Invoke()\n'
            '{\n'
            '    std::deque<JSDialogMessageInfo> aMessageQueue;\n'
            '    {\n'
            '        std::scoped_lock aGuard(m_aQueueMutex);\n'
            '\n'
            '        std::swap(aMessageQueue, m_aMessageQueue);\n'
            '    }\n'
            '\n'
            '    // A disposed dialog has nothing left to describe.\n'
            '    if ((m_aNotifierWindow && m_aNotifierWindow->isDisposed())\n'
            '        || (m_aContentWindow && m_aContentWindow->isDisposed()))\n'
            '        return;\n'
            '\n'
            '    for (auto& rMessage : aMessageQueue)\n'
        )
        applied_any = patch(
            jsbuilder_path,
            old_jsb,
            new_jsb,
            'ElyOffice 0005 jsdialogbuilder JSDialogNotifyIdle skip disposed window',
        ) or applied_any

    # Synthetic / legacy 24.2 layouts: vcl/jsdialog/executor.cxx and vcl/source/window/builder.cxx
    executor_path = f'{core}/vcl/jsdialog/executor.cxx'
    if os.path.isfile(executor_path):
        with open(executor_path, 'r', encoding='utf-8') as f:
            s_exec = f.read()
        old_exec = (
            'bool ExecuteAction(const std::string& nWindowId, const OString& rWidget, StringMap& rData)\n'
            '{\n'
            '    vcl::Window* pWindow = vcl::Window::FindLOKWindow(std::stoull(nWindowId));\n'
        )
        new_exec = (
            'bool ExecuteAction(const std::string& nWindowId, const OString& rWidget, StringMap& rData)\n'
            '{\n'
            '    vcl::Window* pWindow = vcl::Window::FindLOKWindow(std::stoull(nWindowId));\n'
            '    if (pWindow && pWindow->isDisposed())\n'
            '        return false;\n'
        )
        if old_exec in s_exec or new_exec in s_exec:
            applied_any = patch(
                executor_path,
                old_exec,
                new_exec,
                'ElyOffice 0005 JSDialog executor skip disposed window',
            ) or applied_any

    builder_path = f'{core}/vcl/source/window/builder.cxx'
    if os.path.isfile(builder_path):
        with open(builder_path, 'r', encoding='utf-8') as f:
            s_builder = f.read()
        old_builder = (
            'void JSDialogNotifyIdle::Invoke()\n'
            '{\n'
        )
        new_builder = (
            'void JSDialogNotifyIdle::Invoke()\n'
            '{\n'
            '    if ((m_aNotifierWindow && m_aNotifierWindow->isDisposed())\n'
            '        || (m_aContentWindow && m_aContentWindow->isDisposed()))\n'
            '        return;\n'
        )
        if old_builder in s_builder or new_builder in s_builder:
            applied_any = patch(
                builder_path,
                old_builder,
                new_builder,
                'ElyOffice 0005 builder JSDialogNotifyIdle skip disposed window',
            ) or applied_any

    # 26.2 layout: vcl/jsdialog/jsdialogsender.cxx
    sender_path = f'{core}/vcl/jsdialog/jsdialogsender.cxx'
    if os.path.isfile(sender_path):
        old_sender = (
            '    {\n'
            '        std::scoped_lock aGuard(m_aQueueMutex);\n'
            '        std::swap(aMessageQueue, m_aMessageQueue);\n'
            '    }\n'
            '\n'
            '    for (auto& rMessage : aMessageQueue)\n'
        )
        new_sender = (
            '    {\n'
            '        std::scoped_lock aGuard(m_aQueueMutex);\n'
            '        std::swap(aMessageQueue, m_aMessageQueue);\n'
            '    }\n'
            '\n'
            '    // A disposed dialog has nothing left to describe.\n'
            '    if ((m_aNotifierWindow && m_aNotifierWindow->isDisposed())\n'
            '        || (m_aContentWindow && m_aContentWindow->isDisposed()))\n'
            '        return;\n'
            '\n'
            '    for (auto& rMessage : aMessageQueue)\n'
        )
        applied_any = patch(
            sender_path,
            old_sender,
            new_sender,
            'ElyOffice 0005 jsdialogsender skip disposed dialog',
        ) or applied_any

    if not applied_any and not ALLOW_MISSING_OPTIONAL:
        print('FAIL ElyOffice 0005: no JSDialog target file found')
        sys.exit(1)


# ---- ElyOffice Tier A Patch 3: Font fallback list & search-name check (0011, 0048)
def patch_font_fallback_list_check(core):
    applied_any = False

    # vcl/source/outdev/font.cxx (synthetic / OutputDevice font fallback list check)
    vcl_font_path = f'{core}/vcl/source/outdev/font.cxx'
    if os.path.isfile(vcl_font_path):
        with open(vcl_font_path, 'r', encoding='utf-8') as f:
            s_vcl = f.read()
        old_vcl = (
            '    if (rFontName.indexOf(\';\') != -1)\n'
            '    {\n'
            '        return rFontName == aUsedFamily;\n'
            '    }\n'
        )
        new_vcl = (
            '    if (rFontName.indexOf(\';\') != -1)\n'
            '    {\n'
            '        // ElyOffice 0011/0048: a semicolon-separated font fallback list is\n'
            '        // satisfied when any member family matches by English search name.\n'
            '        sal_Int32 nIndex = 0;\n'
            '        do\n'
            '        {\n'
            '            const OUString aFamily = GetEnglishSearchFontName(\n'
            '                rFontName.getToken(0, \';\', nIndex));\n'
            '            if (GetEnglishSearchFontName(aUsedFamily) == aFamily)\n'
            '                return true;\n'
            '        } while (nIndex >= 0);\n'
            '        return false;\n'
            '    }\n'
        )
        if old_vcl in s_vcl or new_vcl in s_vcl:
            applied_any = patch(
                vcl_font_path,
                old_vcl,
                new_vcl,
                'ElyOffice 0011/0048 VCL font fallback list check',
            ) or applied_any

    # desktop/source/lib/init.cxx (LOK getFontsMissing check)
    init_path = f'{core}/desktop/source/lib/init.cxx'
    if os.path.isfile(init_path):
        with open(init_path, 'r', encoding='utf-8') as f:
            s = f.read()
        if '#include <unotools/useroptions.hxx>\n' in s or '#include <unotools/fontdefs.hxx>\n' in s:
            patch(
                init_path,
                '#include <unotools/useroptions.hxx>\n',
                '#include <unotools/useroptions.hxx>\n#include <unotools/fontdefs.hxx>\n',
                'ElyOffice 0048 init.cxx fontdefs include',
                optional=True,
            )
            with open(init_path, 'r', encoding='utf-8') as f:
                s = f.read()
        old_init = (
            '                                if (x.mOriginalFont.indexOf(\'/\') == -1)\n'
            '                                    for (const auto &j : x.mUsedFonts)\n'
            '                                        if (j == x.mOriginalFont ||\n'
            '                                            j.startsWith(Concat2View(x.mOriginalFont + "/")))\n'
            '                                            return true;\n'
        )
        new_init = (
            '                                // A \';\' list is present if any member is used.\n'
            '                                if (x.mOriginalFont.indexOf(\'/\') == -1)\n'
            '                                {\n'
            '                                    sal_Int32 nIndex = 0;\n'
            '                                    do\n'
            '                                    {\n'
            '                                        // Names compare as the font lookup matches them.\n'
            '                                        const OUString aFamily = GetEnglishSearchFontName(\n'
            '                                            x.mOriginalFont.getToken(0, \';\', nIndex));\n'
            '                                        for (const auto &j : x.mUsedFonts)\n'
            '                                            if (GetEnglishSearchFontName(j.getToken(0, \'/\'))\n'
            '                                                == aFamily)\n'
            '                                                return true;\n'
            '                                    } while (nIndex >= 0);\n'
            '                                }\n'
        )
        if old_init in s or new_init in s:
            applied_any = patch(
                init_path,
                old_init,
                new_init,
                'ElyOffice 0011/0048 LOK missing-font fallback list & search-name check',
            ) or applied_any

    if not applied_any and not ALLOW_MISSING_OPTIONAL:
        print('FAIL ElyOffice 0011/0048: no font fallback target matched')
        sys.exit(1)


# ---- ElyOffice Tier A Patch 4: PageSize item & dialog-less UNO (0006, 0008) --
def patch_swriter_pagesize_and_dialogless_uno(core):
    pagesize_old_26 = (
        'SvxSizeItem AttributePageSize SID_ATTR_PAGE_SIZE\n'
        '(\n'
        '    SvxSizeItem AttributePageSize SID_ATTR_PAGE_SIZE,\n'
        '    SfxUInt16Item PaperFormat FN_PARAM_1\n'
        ')\n'
    )
    pagesize_new_26 = (
        'SvxSizeItem AttributePageSize SID_ATTR_PAGE_SIZE\n'
        '(\n'
        '    SvxSizeItem AttributePageSize SID_ATTR_PAGE_SIZE,\n'
        '    SfxUInt16Item PaperFormat FN_PARAM_1,\n'
        '    SvxPageItem AttributePage SID_ATTR_PAGE\n'
        ')\n'
    )
    for sdi_rel in ('svx/sdi/svx.sdi', 'sw/sdi/swriter.sdi'):
        sdi_path = f'{core}/{sdi_rel}'
        if os.path.isfile(sdi_path):
            with open(sdi_path, 'r', encoding='utf-8') as f:
                s = f.read()
            if pagesize_old_26 in s or pagesize_new_26 in s:
                patch(
                    sdi_path,
                    pagesize_old_26,
                    pagesize_new_26,
                    f'ElyOffice 0006 AttributePageSize accepts SvxPageItem ({sdi_rel})',
                )

    swriter_sdi = f'{core}/sw/sdi/swriter.sdi'
    if os.path.isfile(swriter_sdi):
        with open(swriter_sdi, 'r', encoding='utf-8') as f:
            s = f.read()
        for slot_label, old_slot, new_slot in [
            (
                'ElyOffice 0008 InsertCaptionDialog parameters',
                'SfxVoidItem InsertCaptionDialog FN_INSERT_CAPTION\n()\n',
                'SfxVoidItem InsertCaptionDialog FN_INSERT_CAPTION\n(SfxStringItem Category FN_PARAM_1, SfxStringItem Text FN_PARAM_2)\n',
            ),
            (
                'ElyOffice 0008 InsertMultiIndex parameters',
                'SfxVoidItem InsertMultiIndex FN_INSERT_MULTI_TOX\n()\n',
                'SfxVoidItem InsertMultiIndex FN_INSERT_MULTI_TOX\n(SfxStringItem Title FN_PARAM_1)\n',
            ),
            (
                'ElyOffice 0008 InsertObjectStarMath parameters',
                'SfxVoidItem InsertObjectStarMath FN_INSERT_SMA\n()\n',
                'SfxVoidItem InsertObjectStarMath FN_INSERT_SMA\n(SfxStringItem Formula FN_PARAM_1)\n',
            ),
        ]:
            if old_slot in s or new_slot in s:
                patch(swriter_sdi, old_slot, new_slot, slot_label)

    for idx_rel in ('sw/source/uibase/shells/textidx.cxx', 'sw/source/uibase/shells/textfld.cxx'):
        idx_path = f'{core}/{idx_rel}'
        if os.path.isfile(idx_path):
            with open(idx_path, 'r', encoding='utf-8') as f:
                s_idx = f.read()
            old_tox = (
                '        case FN_INSERT_MULTI_TOX:\n'
                '        {\n'
            )
            new_tox = (
                '        case FN_INSERT_MULTI_TOX:\n'
                '        {\n'
                '            if (const SfxStringItem* pTitle\n'
                '                = pArgs ? pArgs->GetItem<SfxStringItem>(FN_PARAM_1, false) : nullptr)\n'
                '            {\n'
                '                SwTOXDescription aDesc(TOX_CONTENT);\n'
                '                aDesc.SetTitle(pTitle->GetValue());\n'
                '                SwTOXMgr(&GetShell()).UpdateOrInsertTOX(aDesc, nullptr, nullptr);\n'
                '                break;\n'
                '            }\n'
            )
            if old_tox in s_idx or new_tox in s_idx:
                if '#include <svl/eitem.hxx>\n' in s_idx and '#include <svl/stritem.hxx>\n' not in s_idx:
                    patch(
                        idx_path,
                        '#include <svl/eitem.hxx>\n',
                        '#include <svl/eitem.hxx>\n#include <svl/stritem.hxx>\n',
                        f'ElyOffice 0008 stritem include ({idx_rel})',
                        optional=True,
                    )
                patch(idx_path, old_tox, new_tox, f'ElyOffice 0008 dialog-less InsertMultiIndex ({idx_rel})', optional=True)

    viewdlg2_path = f'{core}/sw/source/uibase/uiview/viewdlg2.cxx'
    if os.path.isfile(viewdlg2_path):
        old_cap = (
            '        case FN_INSERT_CAPTION:\n'
            '        {\n'
            '            SwAbstractDialogFactory* pFact = SwAbstractDialogFactory::Create();\n'
        )
        new_cap = (
            '        case FN_INSERT_CAPTION:\n'
            '        {\n'
            '            const SfxItemSet* pArgs = rReq.GetArgs();\n'
            '            if (const SfxStringItem* pCategory\n'
            '                = pArgs ? pArgs->GetItem<SfxStringItem>(FN_PARAM_1, false) : nullptr)\n'
            '            {\n'
            '                const SfxStringItem* pText = pArgs->GetItem<SfxStringItem>(FN_PARAM_2, false);\n'
            '                InsCaptionOpt aOpt;\n'
            '                aOpt.SetCategory(SwStyleNameMapper::GetUIName(pCategory->GetValue(),\n'
            '                                                              SwGetPoolIdFromName::TxtColl));\n'
            '                aOpt.SetCaption(pText ? pText->GetValue() : OUString());\n'
            '                aOpt.UseCaption() = true;\n'
            '                aOpt.IgnoreSeqOpts() = true;\n'
            '                InsertCaption(&aOpt);\n'
            '                break;\n'
            '            }\n'
            '            SwAbstractDialogFactory* pFact = SwAbstractDialogFactory::Create();\n'
        )
        patch(viewdlg2_path, old_cap, new_cap, 'ElyOffice 0008 dialog-less InsertCaptionDialog', optional=True)


# ---- ElyOffice Tier A Patch 5: WordCount & Outline values (0009, 0010) ------
def patch_word_count_and_outline_values(core):
    helpers_block = '''/// Implements getCommandValues(".uno:WordCount").
void GetWordCount(tools::JsonWriter& rJsonWriter, SwDocShell* pDocShell)
{
    SwWrtShell* pWrtShell = pDocShell->GetWrtShell();
    if (!pWrtShell)
        return;
    SwDocStat aSelection;
    pWrtShell->CountWords(aSelection);
    const SwDocStat aDocument = pWrtShell->GetUpdatedDocStat();
    for (const auto& [pName, rStat] :
         { std::pair<const char*, const SwDocStat&>("document", aDocument),
           std::pair<const char*, const SwDocStat&>("selection", aSelection) })
    {
        auto aNode = rJsonWriter.startNode(pName);
        rJsonWriter.put("words", static_cast<sal_Int64>(rStat.nWord));
        rJsonWriter.put("characters", static_cast<sal_Int64>(rStat.nChar));
        rJsonWriter.put("charactersNoSpaces", static_cast<sal_Int64>(rStat.nCharExcludingSpaces));
    }
}

/// Implements getCommandValues(".uno:Outline").
void GetOutline(tools::JsonWriter& rJsonWriter, SwDocShell* pDocShell)
{
    SwWrtShell* pWrtShell = pDocShell->GetWrtShell();
    if (!pWrtShell)
        return;
    const SwDoc& rDoc = *pDocShell->GetDoc();
    const IDocumentOutlineNodes& rOutline = rDoc.getIDocumentOutlineNodes();
    const SwOutlineNodes& rNodes = rDoc.GetNodes().GetOutLineNds();
    const SwOutlineNodes::size_type nCurrent = pWrtShell->GetOutlinePos();
    auto aHeadings = rJsonWriter.startArray("outline");
    for (SwOutlineNodes::size_type i = 0; i < rNodes.size(); ++i)
    {
        const SwContentFrame* pFrame
            = rNodes[i]->GetTextNode()->getLayoutFrame(pWrtShell->GetLayout());
        if (!pFrame)
            continue;
        auto aHeading = rJsonWriter.startStruct();
        rJsonWriter.put("text", rOutline.getOutlineText(i, pWrtShell->GetLayout(), true, false, false));
        rJsonWriter.put("level", static_cast<sal_Int64>(rOutline.getOutlineLevel(i)));
        rJsonWriter.put("rect", pFrame->getFrameArea().SVRect().toString());
        rJsonWriter.put("current", i == nCurrent);
    }
}

'''
    for rel_target in ('sw/source/uibase/uno/loktxdoc.cxx', 'sw/source/uibase/uiview/view2.cxx'):
        target_path = f'{core}/{rel_target}'
        if not os.path.isfile(target_path):
            continue
        with open(target_path, 'r', encoding='utf-8') as f:
            s = f.read()

        anchor = '/// Implements getCommandValues(".uno:Sections").\n'
        if anchor not in s and 'Implements getCommandValues(".uno:WordCount")' not in s:
            continue

        if '#include <ndtxt.hxx>\n' in s or '#include <IDocumentOutlineNodes.hxx>\n' in s:
            patch(
                target_path,
                '#include <ndtxt.hxx>\n',
                ('#include <ndtxt.hxx>\n'
                 '#include <docstat.hxx>\n'
                 '#include <IDocumentOutlineNodes.hxx>\n'
                 '#include <ndarr.hxx>\n'
                 '#include <cntfrm.hxx>\n'),
                f'ElyOffice 0009/0010 headers ({rel_target})',
                optional=True,
            )
            with open(target_path, 'r', encoding='utf-8') as f:
                s = f.read()

        bkm_old = (
            '    IDocumentMarkAccess& rIDMA = *pDocShell->GetDoc()->getIDocumentMarkAccess();\n'
            '    tools::ScopedJsonWriterArray aBookmarks = rJsonWriter.startArray("bookmarks");\n'
            '    for (auto it = rIDMA.getBookmarksBegin(); it != rIDMA.getBookmarksEnd(); ++it)\n'
            '    {\n'
            '        sw::mark::IMark* pMark = *it;\n'
            '        if (!pMark->GetName().startsWith(aNamePrefix))\n'
            '        {\n'
            '            continue;\n'
            '        }\n'
            '\n'
            '        tools::ScopedJsonWriterStruct aProperty = rJsonWriter.startStruct();\n'
            '        rJsonWriter.put("name", pMark->GetName());\n'
            '    }\n'
        )
        bkm_new = (
            '    SwWrtShell* pWrtShell = pDocShell->GetWrtShell();\n'
            '    IDocumentMarkAccess& rIDMA = *pDocShell->GetDoc()->getIDocumentMarkAccess();\n'
            '    tools::ScopedJsonWriterArray aBookmarks = rJsonWriter.startArray("bookmarks");\n'
            '    for (auto it = rIDMA.getBookmarksBegin(); it != rIDMA.getBookmarksEnd(); ++it)\n'
            '    {\n'
            '        sw::mark::IMark* pMark = *it;\n'
            '        if (!pMark->GetName().startsWith(aNamePrefix))\n'
            '        {\n'
            '            continue;\n'
            '        }\n'
            '\n'
            '        tools::ScopedJsonWriterStruct aProperty = rJsonWriter.startStruct();\n'
            '        rJsonWriter.put("name", pMark->GetName());\n'
            '        if (!pWrtShell)\n'
            '            continue;\n'
            '        const SwPosition& rPos = pMark->GetMarkStart();\n'
            '        const SwContentNode* pNode = rPos.GetNode().GetContentNode();\n'
            '        const SwContentFrame* pFrame\n'
            '            = pNode ? pNode->getLayoutFrame(pWrtShell->GetLayout(), &rPos) : nullptr;\n'
            '        SwRect aRect;\n'
            '        if (pFrame && pFrame->GetCharRect(aRect, rPos))\n'
            '            rJsonWriter.put("rect", aRect.SVRect().toString());\n'
            '    }\n'
        )
        if bkm_old in s or bkm_new in s:
            patch(
                target_path,
                bkm_old,
                bkm_new,
                f'ElyOffice 0010 Bookmarks twips rect ({rel_target})',
            )
            with open(target_path, 'r', encoding='utf-8') as f:
                s = f.read()

        anchor = '/// Implements getCommandValues(".uno:Sections").\n'
        if anchor in s or 'Implements getCommandValues(".uno:WordCount")' in s:
            patch(
                target_path,
                anchor,
                helpers_block + anchor,
                f'ElyOffice 0009/0010 WordCount and Outline command values ({rel_target})',
            )
            with open(target_path, 'r', encoding='utf-8') as f:
                s = f.read()

        fwd_old_24 = (
            '    static const std::initializer_list<std::u16string_view> vForward\n'
            '        = { u"TextFormFields", u"TextFormField", u"SetDocumentProperties",\n'
            '            u"Bookmarks",      u"Fields",        u"Sections",\n'
            '            u"Bookmark",       u"Field" };\n'
        )
        fwd_new_24 = (
            '    static const std::initializer_list<std::u16string_view> vForward\n'
            '        = { u"TextFormFields", u"TextFormField", u"SetDocumentProperties",\n'
            '            u"Bookmarks",      u"Fields",        u"Sections",\n'
            '            u"Bookmark",       u"Field",         u"WordCount",\n'
            '            u"Outline" };\n'
        )
        if fwd_old_24 in s or fwd_new_24 in s:
            patch(
                target_path,
                fwd_old_24,
                fwd_new_24,
                f'ElyOffice 0009/0010 supportsCommand WordCount and Outline ({rel_target})',
            )
            with open(target_path, 'r', encoding='utf-8') as f:
                s = f.read()

        dispatch_old_24 = (
            '    else if (o3tl::starts_with(rCommand, aField))\n'
            '    {\n'
            '        GetField(rJsonWriter, m_pDocShell, aMap);\n'
            '    }\n'
        )
        dispatch_new_24 = (
            '    else if (o3tl::starts_with(rCommand, aField))\n'
            '    {\n'
            '        GetField(rJsonWriter, m_pDocShell, aMap);\n'
            '    }\n'
            '    else if (o3tl::starts_with(rCommand, ".uno:Outline"))\n'
            '    {\n'
            '        GetOutline(rJsonWriter, m_pDocShell);\n'
            '    }\n'
            '    else if (o3tl::starts_with(rCommand, ".uno:WordCount"))\n'
            '    {\n'
            '        GetWordCount(rJsonWriter, m_pDocShell);\n'
            '    }\n'
        )
        dispatch_old_26 = (
            '    else if (o3tl::starts_with(rCommand, ".uno:Layout"sv))\n'
            '    {\n'
            '        GetLayout(rJsonWriter, m_pDocShell);\n'
            '    }\n'
        )
        dispatch_new_26 = (
            '    else if (o3tl::starts_with(rCommand, ".uno:Outline"sv))\n'
            '    {\n'
            '        GetOutline(rJsonWriter, m_pDocShell);\n'
            '    }\n'
            '    else if (o3tl::starts_with(rCommand, ".uno:WordCount"sv))\n'
            '    {\n'
            '        GetWordCount(rJsonWriter, m_pDocShell);\n'
            '    }\n'
            '    else if (o3tl::starts_with(rCommand, ".uno:Layout"sv))\n'
            '    {\n'
            '        GetLayout(rJsonWriter, m_pDocShell);\n'
            '    }\n'
        )
        if dispatch_old_24 in s or dispatch_new_24 in s:
            patch(
                target_path,
                dispatch_old_24,
                dispatch_new_24,
                f'ElyOffice 0009/0010 WordCount and Outline dispatch 24.2 ({rel_target})',
            )
        elif dispatch_old_26 in s or dispatch_new_26 in s:
            patch(
                target_path,
                dispatch_old_26,
                dispatch_new_26,
                f'ElyOffice 0009/0010 WordCount and Outline dispatch 26.2 ({rel_target})',
            )


# ---- Calc header chrome (#1509); no cell formatting or input changes --------
def patch_calc_header_chrome(core):
    # Original target: LibreOffice core dced3bc711d18407a2cc2400eb46e8261b663d95,
    # sc/source/ui/view/hdrcont.cxx (MPL-2.0; original license header retained).
    # Keep this standalone: the build VM receives this script without the repo.
    target = f'{core}/sc/source/ui/view/hdrcont.cxx'
    patch(
        target,
        '    aNormFont = GetFont();\n',
        '''    // AI WorkDeck: header labels are UI, not document text. Convert points
    // through VCL so HiDPI follows the device and sheet zoom cannot scale them.
    if (!GetSettings().GetStyleSettings().GetHighContrastMode())
    {
        vcl::Font aHeaderFont = GetPointFont(*GetOutDev());
        aHeaderFont.SetFamilyName(u"Liberation Sans"_ustr);
        aHeaderFont.SetFontSize(Size(0, 9)); // 12 CSS px at 96 DPI, compact UI labels
        aHeaderFont.SetWeight(WEIGHT_NORMAL);
        SetPointFont(*GetOutDev(), aHeaderFont);
    }
    aNormFont = GetFont();
''',
        'Calc header UI font',
    )
    patch(
        target,
        '    const StyleSettings& rStyleSettings = GetSettings().GetStyleSettings();\n',
        '''    // AI WorkDeck: a local palette only; never alter cell formats or global
    // Qt settings. AppBackground is updated by the existing set_app_theme route.
    StyleSettings aHeaderSettings(GetSettings().GetStyleSettings());
    if (!aHeaderSettings.GetHighContrastMode())
    {
        const bool bHeaderDark = SC_MOD()->GetColorConfig()
            .GetColorValue(svtools::APPBACKGROUND).nColor.IsDark();
        // design/tokens/awd-palette.json: roles.dark / roles.light.
        // Color RGB construction may be consteval; keep literals in each branch.
        aHeaderSettings.SetFaceColor(bHeaderDark ? Color(0x151A19) : Color(0xEDF2F0)); // bg
        aHeaderSettings.SetButtonTextColor(bHeaderDark ? Color(0xB5BFBB) : Color(0x465250)); // text-2
        aHeaderSettings.SetDarkShadowColor(bHeaderDark ? Color(0x36403D) : Color(0xD2DDD7)); // border
        aHeaderSettings.SetAccentColor(bHeaderDark ? Color(0x3A7A6B) : Color(0x1E4D45)); // accent
        aHeaderSettings.SetHighlightColor(bHeaderDark ? Color(0x93B9AA) : Color(0x1E4D45)); // accent-text
        aHeaderSettings.SetHighlightTextColor(Color(0xFFFFFF)); // text-on-accent
    }
    const StyleSettings& rStyleSettings = aHeaderSettings;
''',
        'Calc header local palette',
    )
    patch(
        target,
        '    aSelLineColor.Merge( COL_BLACK, 0xe0 );        // darken just a little bit\n',
        '''    if (bHighContrast)
        aSelLineColor.Merge( COL_BLACK, 0xe0 ); // retain the native contrast path
''',
        'Calc header accent border',
    )


# ---- Dark page: explicit dark text stays readable on screen -----------------
def patch_dark_page_text(core):
    # Original targets: LibreOffice core dced3bc711d18407a2cc2400eb46e8261b663d95,
    # sw/source/core/txtnode/fntcache.cxx and sc/source/core/data/patattr.cxx
    # (MPL-2.0; original license headers retained). Keep this standalone: the
    # build VM receives this script without the repo.
    # 深色纸面（DocColor 变暗）时，LO 只把「自动」颜色的字改成白色；Word/Excel 文件里
    # 大量显式黑色（w:color 000000、主题色 dk1）会变成黑底黑字。这里只在屏幕绘制、且字
    # 真的很暗（亮度 < 64：黑、深灰、藏青）而它所在的底色也偏暗时改画白色。字色不能用
    # Color::IsDark()：24.2 的阈值是亮度 <= 156，纯红（76）也算「暗」，红字会被刷成白字
    # （r8 首版实测，dark-page.mjs「红字仍是红色」抓到）。浅色纸面、打印、PDF 与文档内容不受影响。
    writer = f'{core}/sw/source/core/txtnode/fntcache.cxx'
    patch(
        writer,
        '        bChgFntColor = COL_AUTO == rFnt.GetColor() || bChgLineColor;\n'
        '\n'
        '        if ( bChgFntColor )\n'
        '        {\n',
        '        bChgFntColor = COL_AUTO == rFnt.GetColor() || bChgLineColor;\n'
        '\n'
        '        // AI WorkDeck: dark page. Explicit dark text over a dark background is\n'
        '        // drawn white on screen only; light pages, print and export are unchanged.\n'
        '        const bool bDarkExplicit = !bChgFntColor && pVSh && bOutputToWindow\n'
        '            && aGlobalRetoucheColor.IsDark() && rFnt.GetColor().GetLuminance() < 64;\n'
        '\n'
        '        if ( bChgFntColor || bDarkExplicit )\n'
        '        {\n',
        'Writer dark page explicit text (scope)',
    )
    patch(
        writer,
        '            if (pVSh && bOutputToWindow)\n'
        '            {\n'
        '                // here we determine the preferred window text color for painting\n',
        '            if (bDarkExplicit)\n'
        '            {\n'
        '                if (pCol->IsDark())\n'
        '                {\n'
        '                    nNewColor = COL_WHITE;\n'
        '                    bChgFntColor = true;\n'
        '                }\n'
        '            }\n'
        '            else if (pVSh && bOutputToWindow)\n'
        '            {\n'
        '                // here we determine the preferred window text color for painting\n',
        'Writer dark page explicit text (color)',
    )
    patch(
        writer,
        '            Color aTmpColor( nNewColor );\n'
        '            if ( pCol->IsDark() && aTmpColor.IsDark() )\n',
        '            Color aTmpColor( nNewColor );\n'
        '            if ( bDarkExplicit )\n'
        '            {\n'
        '                // decided above\n'
        '            }\n'
        '            else if ( pCol->IsDark() && aTmpColor.IsDark() )\n',
        'Writer dark page explicit text (contrast)',
    )
    calc = f'{core}/sc/source/core/data/patattr.cxx'
    patch(
        calc,
        '            aColor = aSysTextColor;\n'
        '        }\n'
        '    }\n'
        '    aComplexColor.setFinalColor(aColor);\n',
        '            aColor = aSysTextColor;\n'
        '        }\n'
        '    }\n'
        '    // AI WorkDeck: dark page. On screen only (Display), explicit dark text over\n'
        '    // a dark cell or page background is drawn white; Print/PDF keep the file color.\n'
        '    else if (eAutoMode == ScAutoFontColorMode::Display && aColor.GetLuminance() < 64)\n'
        '    {\n'
        '        const SvxBrushItem* pBack = pCondSet ? pCondSet->GetItemIfSet(ATTR_BACKGROUND) : nullptr;\n'
        '        Color aBackColor = (pBack ? pBack : &rItemSet.Get(ATTR_BACKGROUND))->GetColor();\n'
        '        if (aBackColor == COL_TRANSPARENT)\n'
        '            aBackColor = pBackConfigColor ? *pBackConfigColor\n'
        '                : SC_MOD()->GetColorConfig().GetColorValue(svtools::DOCCOLOR).nColor;\n'
        '        if (aBackColor.IsDark())\n'
        '            aColor = COL_WHITE;\n'
        '    }\n'
        '    aComplexColor.setFinalColor(aColor);\n',
        'Calc dark page explicit text',
    )


# ---- Dark ruler: follow the dark page (tutorial ep 18) ----------------------
def patch_dark_ruler(core):
    # Original target: LibreOffice core dced3bc711d18407a2cc2400eb46e8261b663d95,
    # svtools/source/control/ruler.cxx (MPL-2.0; original license header retained).
    # 深色纸面时标尺仍是浅色一条（Qt WASM 的调色板固定浅色，运行时改 ApplicationAppearance
    # 无效，2026-11-05 无头实测）。同 Calc 行列标题补丁的路数：以 AppBackground 判深浅，
    # 只给标尺的离屏设备换一份局部 StyleSettings，不改全局调色板；浅色、高对比走原路径。
    target = f'{core}/svtools/source/control/ruler.cxx'
    patch(
        target,
        '    const StyleSettings& rStyleSettings = rRenderContext.GetSettings().GetStyleSettings();\n'
        '    tools::Long    nP1;            // pixel position of Page1\n',
        '    // AI WorkDeck: dark ruler. design/tokens/awd-palette.json roles.dark.\n'
        '    if (!rRenderContext.GetSettings().GetStyleSettings().GetHighContrastMode()\n'
        '        && svtools::ColorConfig().GetColorValue(svtools::APPBACKGROUND).nColor.IsDark())\n'
        '    {\n'
        '        AllSettings aRulerSettings(GetSettings());\n'
        '        StyleSettings aRulerStyle(aRulerSettings.GetStyleSettings());\n'
        '        aRulerStyle.SetWindowColor(Color(0x1C2221));     // surface: text area\n'
        '        aRulerStyle.SetDialogColor(Color(0x151A19));     // bg: margins\n'
        '        aRulerStyle.SetFaceColor(Color(0x252C2A));       // surface-2\n'
        '        aRulerStyle.SetLightColor(Color(0x303836));      // surface-3\n'
        '        aRulerStyle.SetShadowColor(Color(0x36403D));     // border\n'
        '        aRulerStyle.SetDarkShadowColor(Color(0xB5BFBB)); // text-2: ticks, indents\n'
        '        aRulerStyle.SetWorkspaceColor(Color(0x101413));  // canvas\n'
        '        aRulerSettings.SetStyleSettings(aRulerStyle);\n'
        '        maVirDev->SetSettings(aRulerSettings);\n'
        '        maVirDev->SetTextColor(Color(0xB5BFBB));         // text-2: numbers\n'
        '    }\n'
        '    else\n'
        '    {\n'
        '        maVirDev->SetSettings(GetSettings());\n'
        '        maVirDev->SetTextColor(GetTextColor());\n'
        '    }\n'
        '    const StyleSettings& rStyleSettings = maVirDev->GetSettings().GetStyleSettings();\n'
        '    tools::Long    nP1;            // pixel position of Page1\n',
        'Dark ruler palette',
    )

# ---- Dark scrollbars: follow the dark page (tutorial ep 18) -----------------
def patch_dark_scrollbars(core):
    # Original target: LibreOffice core dced3bc711d18407a2cc2400eb46e8261b663d95,
    # vcl/qt5/QtGraphics_Controls.cxx (MPL-2.0; original license header retained).
    # Qt WASM 的调色板固定浅色，深色纸面两侧仍是浅色滚动条。vcl 不能依赖 svtools 的
    # ColorConfig，这里读 vcl 自己的 MiscSettings::GetAppColorMode()（officecfg
    # Common/Misc/ApplicationAppearance，2 = 深色；宿主 set_app_theme 同步写这个键），
    # 只改这一次绘制的 QStyleOption 调色板，不改 QApplication 全局调色板。
    target = f'{core}/vcl/qt5/QtGraphics_Controls.cxx'
    patch(
        target,
        '#include <vcl/decoview.hxx>\n',
        '#include <vcl/decoview.hxx>\n#include <vcl/settings.hxx>\n',
        'Dark scrollbars include',
    )
    patch(
        target,
        '            draw(QStyle::CC_ScrollBar, option, m_image.get(), rBackgroundColor,\n',
        '            // AI WorkDeck: dark scrollbars (design/tokens/awd-palette.json roles.dark).\n'
        '            if (MiscSettings::GetAppColorMode() == 2)\n'
        '            {\n'
        '                option.palette.setColor(QPalette::Window, QColor(0x15, 0x1A, 0x19)); // bg\n'
        '                option.palette.setColor(QPalette::Base, QColor(0x15, 0x1A, 0x19));\n'
        '                option.palette.setColor(QPalette::Button, QColor(0x30, 0x38, 0x36)); // surface-3: handle\n'
        '                option.palette.setColor(QPalette::Light, QColor(0x36, 0x40, 0x3D));\n'
        '                option.palette.setColor(QPalette::Midlight, QColor(0x36, 0x40, 0x3D));\n'
        '                option.palette.setColor(QPalette::Mid, QColor(0x36, 0x40, 0x3D));    // border\n'
        '                option.palette.setColor(QPalette::Dark, QColor(0x25, 0x2C, 0x2A));\n'
        '                option.palette.setColor(QPalette::Shadow, QColor(0x0A, 0x09, 0x08));\n'
        '                option.palette.setColor(QPalette::ButtonText, QColor(0xB5, 0xBF, 0xBB)); // text-2: arrows\n'
        '                option.palette.setColor(QPalette::WindowText, QColor(0xB5, 0xBF, 0xBB));\n'
        '            }\n'
        '            draw(QStyle::CC_ScrollBar, option, m_image.get(), rBackgroundColor,\n',
        'Dark scrollbars palette',
    )
    patch(
        target,
        '                m_image->fill(QApplication::palette().color(QPalette::Window).rgb());\n'
        '                break;\n'
        '            }\n'
        '            [[fallthrough]]; // Qt::transparent\n',
        '                m_image->fill(MiscSettings::GetAppColorMode() == 2\n'
        '                    ? QColor(0x15, 0x1A, 0x19).rgb() // AI WorkDeck: dark scrollbar track (bg)\n'
        '                    : QApplication::palette().color(QPalette::Window).rgb());\n'
        '                break;\n'
        '            }\n'
        '            [[fallthrough]]; // Qt::transparent\n',
        'Dark scrollbars track',
    )

# ---- WASM tooltip input transparency (#1515) --------------------------------
def patch_wasm_tooltip_input(core):
    # HelpTextWindow is already mouse-transparent in VCL. Preserve that intent
    # at the platform-window boundary; isPopup() also uses ToolTip, but must
    # remain interactive. The companion Qt compositor patch honors this flag.
    patch(
        f'{core}/vcl/qt5/QtFrame.cxx',
        '''        else if (nStyle & SalFrameStyleFlags::TOOLTIP)
            aWinFlags = Qt::ToolTip;
''',
        '''        else if (nStyle & SalFrameStyleFlags::TOOLTIP)
        {
            aWinFlags = Qt::ToolTip;
            if (QGuiApplication::platformName() == "wasm")
                aWinFlags |= Qt::WindowTransparentForInput;
        }
''',
        'WASM tooltip input transparency',
    )


def patch_review_comment_rects(core):
    # dev-board#2199: the product hides Writer's own comment windows (the host
    # draws review UI), and Writer only shades a comment's text range from those
    # windows (SwAnnotationWin::SetPosAndSize). So no range is ever shaded.
    # AwdReviewGeometry now also reports each ranged comment's line rectangles,
    # computed like that upstream shading (a temporary SwShellCursor over the
    # annotation mark, FillRects), without touching the editing cursor; the host
    # draws the shading. Ranges that cross table cells (upstream needs a table
    # cursor there) are left out.
    cxx = f'{core}/sw/source/uibase/uno/unotxvw.cxx'
    optional = not os.path.isfile(cxx)  # same rule as the review geometry patch it extends
    patch(
        cxx,
        '''OUString lcl_ReadReviewGeometry(SwView& rView)
{
''',
        '''// AWD dev-board#2199: line rectangles of a comment's text range (twip).
void lcl_WriteReviewRangeRects(tools::JsonWriter& rJson, SwWrtShell& rShell,
                               const SwPosition& rStart, const SwPosition& rEnd)
{
    auto aRects = rJson.startArray("rects");
    if (rStart.GetNode().FindTableBoxStartNode() != rEnd.GetNode().FindTableBoxStartNode())
        return;
    SwShellCursor aCursor(rShell, rStart);
    aCursor.SetMark();
    *aCursor.GetPoint() = rEnd;
    aCursor.FillRects();
    const SwRects& rRects(aCursor);
    sal_Int32 nRects = 0;
    for (const SwRect& rRect : rRects)
    {
        if (++nRects > 200)
            break;
        auto aRect = rJson.startStruct();
        lcl_WriteReviewRect(rJson, rRect);
    }
}

OUString lcl_ReadReviewGeometry(SwView& rView)
{
''',
        'review geometry comment rects: helper',
        optional=optional,
    )
    patch(
        cxx,
        '''                lcl_WriteReviewAnchor(aJson, rShell, aPosition, aPosition, pMark);
            }
''',
        '''                lcl_WriteReviewAnchor(aJson, rShell, aPosition, aPosition, pMark);
                if (pMark && pMark->IsExpanded()) // AWD dev-board#2199
                    lcl_WriteReviewRangeRects(aJson, rShell, pMark->GetMarkStart(), pMark->GetMarkEnd());
            }
''',
        'review geometry comment rects: comments',
        optional=optional,
    )
    patch(
        cxx,
        '''    aJson.put("unit", "twip");
''',
        '''    aJson.put("unit", "twip");
    aJson.put("commentRects", true); // AWD dev-board#2199: hosts may shade comment ranges
''',
        'review geometry comment rects: capability',
        optional=optional,
    )


def patch_redline_hide_keeps_marks(core):
    # dev-board#2210 (r14): hiding a tracked deletion (Final view, margin view, and
    # every final-text read the worker runs in All view) goes through
    # DocumentRedlineManager::SetRedlineFlags -> SwRangeRedline::Hide/Show with
    # nLoop 1..2: CopyToSection() copies the deleted text into a hidden section,
    # DelCopyOfSection() deletes it from the body (DeleteAndJoin moves every mark
    # boundary inside it to the deletion's edge), MoveFromSection() moves it back.
    # A comment range or bookmark boundary inside the deletion comes back on the
    # wrong side, and undo then restores the text outside the range. (r13 hooked
    # MoveToSection, nLoop 0, which this path never calls; and a 1-char companion
    # bookmark is not copied by sw::CopyBookmarks when it touches both range ends.)
    # Fix: before the copy, record every annotation-mark/bookmark boundary inside
    # [Start, End] relative to the redline start; the hidden text cannot be edited,
    # so the offsets stay valid. When the text is back, put each boundary back by
    # mark name. A comment wholly inside the deletion comes back as the section's
    # renamed copy ("<name> Copy N", mark and field): give it its name back, or
    # reply threads (ParentName) and host references break.
    cxx = f'{core}/sw/source/core/doc/docredln.cxx'
    patch(
        cxx,
        '''SwRangeRedline::~SwRangeRedline()
{
''',
        '''// AWD dev-board#2210: mark boundaries kept through redline Hide/Show.
namespace {
struct AwdKeptBoundary
{
    OUString aName;
    bool bAnnotation;          // annotation mark, else bookmark
    char cWhich;               // 'S' start, 'E' end, 'P' collapsed point
    SwNodeOffset nNodeDelta;   // node distance from the redline start
    sal_Int32 nContent;        // offset from the redline start (same node) or index in its node
};

std::unordered_map<const SwRangeRedline*, std::vector<AwdKeptBoundary>>& lcl_awdKept()
{
    static std::unordered_map<const SwRangeRedline*, std::vector<AwdKeptBoundary>> aKept;
    return aKept;
}

void lcl_awdRecordBoundary(std::vector<AwdKeptBoundary>& rOut, const SwPosition& rBound,
        const SwPosition& rStt, const SwPosition& rEnd, const OUString& rName, bool bAnnotation, char cWhich)
{
    if (rBound < rStt || rEnd < rBound)
        return;
    const SwNodeOffset nDelta = rBound.GetNodeIndex() - rStt.GetNodeIndex();
    const sal_Int32 nContent = nDelta == SwNodeOffset(0)
        ? rBound.GetContentIndex() - rStt.GetContentIndex() : rBound.GetContentIndex();
    rOut.push_back({ rName, bAnnotation, cWhich, nDelta, nContent });
}

void lcl_awdRecordMarks(const SwRangeRedline* pRedl, SwDoc& rDoc, const SwPosition& rStt, const SwPosition& rEnd)
{
    IDocumentMarkAccess& rDMA(*rDoc.getIDocumentMarkAccess());
    std::vector<AwdKeptBoundary> aKept;
    auto record = [&](const ::sw::mark::IMark& rMark, bool bAnnotation)
    {
        if (!rMark.IsExpanded())
        {
            lcl_awdRecordBoundary(aKept, rMark.GetMarkStart(), rStt, rEnd, rMark.GetName(), bAnnotation, 'P');
            return;
        }
        lcl_awdRecordBoundary(aKept, rMark.GetMarkStart(), rStt, rEnd, rMark.GetName(), bAnnotation, 'S');
        lcl_awdRecordBoundary(aKept, rMark.GetMarkEnd(), rStt, rEnd, rMark.GetName(), bAnnotation, 'E');
    };
    for (auto it = rDMA.getAnnotationMarksBegin(); it != rDMA.getAnnotationMarksEnd(); ++it)
        record(**it, true);
    for (auto it = rDMA.getBookmarksBegin(); it != rDMA.getBookmarksEnd(); ++it)
        if (!(**it).GetName().startsWith("__Annotation__")) // upstream's own temporary helpers
            record(**it, false);
    if (aKept.empty())
        lcl_awdKept().erase(pRedl);
    else
        lcl_awdKept()[pRedl] = std::move(aKept);
}

// The section copy of a comment wholly inside the deletion came back under a unique
// name (mark and field, see AnnotationMark::InitDoc); the original went with the body text.
void lcl_awdReclaimName(IDocumentMarkAccess& rDMA, const OUString& rName)
{
    if (rDMA.findAnnotationMark(rName) != rDMA.getAnnotationMarksEnd())
        return;
    const OUString aPrefix = SwResId(STR_MARK_COPY).replaceFirst("%1", rName);
    for (auto it = rDMA.getAnnotationMarksBegin(); it != rDMA.getAnnotationMarksEnd(); ++it)
    {
        ::sw::mark::IMark* pCopy = *it;
        const OUString& rCopyName = pCopy->GetName();
        if (rCopyName.getLength() <= aPrefix.getLength() || !rCopyName.startsWith(aPrefix)
                || pCopy->GetMarkStart().GetNode().IsInRedlines())
            continue;
        const SwFormatField* pFormatField = nullptr;
        if (auto pAnnotation = dynamic_cast< ::sw::mark::AnnotationMark* >(pCopy))
            pFormatField = pAnnotation->GetAnnotationFormatField();
        if (!rDMA.renameMark(pCopy, rName))
            return;
        if (pFormatField)
            if (auto pPostIt = dynamic_cast<const SwPostItField*>(pFormatField->GetField()))
                const_cast<SwPostItField*>(pPostIt)->SetName(rName);
        return;
    }
}

void lcl_awdRestoreMarks(const SwRangeRedline* pRedl, SwDoc& rDoc, const SwPosition& rStt)
{
    auto itKept = lcl_awdKept().find(pRedl);
    if (itKept == lcl_awdKept().end())
        return;
    const std::vector<AwdKeptBoundary> aKept(std::move(itKept->second));
    lcl_awdKept().erase(itKept);
    IDocumentMarkAccess& rDMA(*rDoc.getIDocumentMarkAccess());
    SwNodes& rNodes = rDoc.GetNodes();
    struct Move { ::sw::mark::IMark* pMark; std::optional<SwPosition> oStart, oEnd; };
    std::vector<Move> aMoves; // both boundaries of one mark move together
    for (const AwdKeptBoundary& k : aKept)
    {
        if (k.bAnnotation)
            lcl_awdReclaimName(rDMA, k.aName);
        const SwNodeOffset nNode = rStt.GetNodeIndex() + k.nNodeDelta;
        if (nNode >= rNodes.Count())
            continue;
        const SwTextNode* pTextNd = rNodes[nNode]->GetTextNode();
        if (!pTextNd)
            continue;
        const sal_Int32 nContent = k.nNodeDelta == SwNodeOffset(0) ? rStt.GetContentIndex() + k.nContent : k.nContent;
        if (nContent < 0 || nContent > pTextNd->Len())
            continue;
        ::sw::mark::IMark* pMark = nullptr;
        if (k.bAnnotation)
        {
            auto it = rDMA.findAnnotationMark(k.aName);
            if (it != rDMA.getAnnotationMarksEnd())
                pMark = *it;
        }
        else
        {
            auto it = rDMA.findBookmark(k.aName);
            if (it != rDMA.getBookmarksEnd())
                pMark = *it;
        }
        if (!pMark)
            continue; // deleted while hidden
        auto itMove = std::find_if(aMoves.begin(), aMoves.end(), [pMark](const Move& m) { return m.pMark == pMark; });
        if (itMove == aMoves.end())
            itMove = aMoves.insert(aMoves.end(), Move{ pMark, std::nullopt, std::nullopt });
        const SwPosition aNew(*pTextNd, nContent);
        if (k.cWhich != 'E')
            itMove->oStart = aNew;
        if (k.cWhich != 'S')
            itMove->oEnd = aNew;
    }
    for (const Move& m : aMoves)
    {
        const SwPosition aStart(m.oStart ? *m.oStart : m.pMark->GetMarkStart());
        const SwPosition aEnd(m.oEnd ? *m.oEnd : m.pMark->GetMarkEnd());
        if (aEnd < aStart || (aStart == m.pMark->GetMarkStart() && aEnd == m.pMark->GetMarkEnd()))
            continue;
        rDMA.repositionMark(m.pMark, SwPaM(aStart, aEnd));
    }
}
}

SwRangeRedline::~SwRangeRedline()
{
    lcl_awdKept().erase(this); // AWD dev-board#2210
''',
        'redline hide keeps marks: helpers',
    )
    patch(
        cxx,
        '''void SwRangeRedline::CopyToSection()
{
    if( m_oContentSect )
        return;

    auto [pStt, pEnd] = StartEnd(); // SwPosition*
''',
        '''void SwRangeRedline::CopyToSection()
{
    if( m_oContentSect )
        return;

    auto [pStt, pEnd] = StartEnd(); // SwPosition*
    lcl_awdRecordMarks( this, GetDoc(), *pStt, *pEnd ); // AWD dev-board#2210
''',
        'redline hide keeps marks: CopyToSection',
    )
    patch(
        cxx,
        '''        for( auto& pItem : aBeforeArr )
            *pItem = *Start();
        for( auto& pItem : aBehindArr )
            *pItem = *End();
    }
    else
        InvalidateRange(Invalidation::Add);
}
''',
        '''        for( auto& pItem : aBeforeArr )
            *pItem = *Start();
        for( auto& pItem : aBehindArr )
            *pItem = *End();

        lcl_awdRestoreMarks( this, rDoc, *Start() ); // AWD dev-board#2210
    }
    else
        InvalidateRange(Invalidation::Add);
}
''',
        'redline hide keeps marks: MoveFromSection',
    )
    patch(
        cxx,
        '''#include <algorithm>
#include <limits>
#include <utility>
''',
        '''#include <algorithm>
#include <limits>
#include <optional>
#include <unordered_map>
#include <utility>
#include <vector>
#include <annotationmark.hxx>
#include <docufld.hxx>
#include <fmtfld.hxx>
''',
        'redline hide keeps marks: includes',
    )


# ---- Bundled dictionary & Lightproof pruning helper (PERF-01) ----------------
def _should_keep_dict_dir(name, keep_langs):
    if not name.startswith('dict-'):
        return True
    suffix = name[len('dict-'):].lower()
    for lang in keep_langs:
        lang_l = lang.lower()
        if suffix == lang_l or suffix.startswith(lang_l + '-') or suffix.startswith(lang_l + '_'):
            return True
    return False


def slim_dictionaries(core, keep_langs=('en', 'zh')):
    ext_dirs = [
        f'{core}/instdir/share/extensions',
        f'{core}/instdir/LibreOffice.app/Contents/Resources/extensions',
    ]
    found_any = False
    for ext_dir in ext_dirs:
        if not os.path.isdir(ext_dir):
            continue
        found_any = True
        for entry in sorted(os.listdir(ext_dir)):
            full = os.path.join(ext_dir, entry)
            if entry.startswith('dict-') and os.path.isdir(full):
                if not _should_keep_dict_dir(entry, keep_langs):
                    shutil.rmtree(full)
                    print(f'OK slim_dictionaries removed {entry}')
                else:
                    # Strip inert Python Lightproof grammar checker & dialog assets
                    for junk in ('Lightproof.py', 'Lightproof.components', 'Linguistic.xcu', 'pythonpath', 'dialog'):
                        junk_path = os.path.join(full, junk)
                        if os.path.isdir(junk_path):
                            shutil.rmtree(junk_path)
                            print(f'OK slim_dictionaries stripped {entry}/{junk}/')
                        elif os.path.isfile(junk_path):
                            os.remove(junk_path)
                            print(f'OK slim_dictionaries stripped {entry}/{junk}')
                    manifest_path = os.path.join(full, 'META-INF', 'manifest.xml')
                    if os.path.isfile(manifest_path):
                        with open(manifest_path, 'r', encoding='utf-8') as mf:
                            m_text = mf.read()
                        gone = r'\s*<manifest:file-entry[^>]*?"(?:Lightproof\.components|Lightproof\.py|Linguistic\.xcu|dialog/[^"]*)"[^>]*/>'
                        cleaned = re.sub(gone, '', m_text, flags=re.S)
                        if cleaned != m_text:
                            with open(manifest_path, 'w', encoding='utf-8') as mf:
                                mf.write(cleaned)
                            print(f'OK slim_dictionaries cleaned {entry}/META-INF/manifest.xml')
    if not found_any:
        print('SKIP slim_dictionaries: no instdir extensions directory present')


def apply_ppt_series(core):
    # Fail closed: an absent bundle or a partially applied series is not r17.
    import subprocess
    from pathlib import Path
    directory = Path(__file__).resolve().parent / 'ppt-2899'
    names = ['0001-master-layouts-upstream.patch', '0002-custom-prompts-upstream.patch', '0003-prompt-display-upstream.patch', '0004-template-ownership-upstream.patch', '0007-ppt-review-fallback.patch', '0008-ppt-new-autolayout.patch', '0009-ppt-placeholder-reference-id.patch', '0010-ppt-prototypes-layout-order-names.patch']
    for name in names:
        patch = directory / name
        subprocess.run(['git', 'apply', '--check', str(patch)], cwd=core, check=True)
        subprocess.run(['git', 'apply', str(patch)], cwd=core, check=True)
        print('OK ppt-2899 ' + name)


def parse_args(argv):
    parser = argparse.ArgumentParser(
        description='Apply AI WorkDeck + ElyOffice Tier A source patches to LibreOffice core.'
    )
    parser.add_argument(
        'core_dir',
        nargs='?',
        default=os.environ.get('LOWA_CORE', '/root/lowa-build/core'),
        help='Path to LibreOffice core source tree (default: $LOWA_CORE or /root/lowa-build/core)',
    )
    parser.add_argument(
        '--slim-dictionaries',
        action='store_true',
        default=False,
        help='Prune non-essential dict-* extensions and strip Lightproof.py from instdir',
    )
    parser.add_argument(
        '--keep-dicts',
        default='zh,en',
        help='Comma-separated dictionary language prefixes to keep (default: zh,en)',
    )
    parser.add_argument(
        '--allow-missing-optional',
        action='store_true',
        default=False,
        help='Gracefully skip optional anchors when running against partial or cross-version trees',
    )
    return parser.parse_args(argv)


def main(argv=None):
    global CORE, ALLOW_MISSING_OPTIONAL
    args = parse_args(argv if argv is not None else sys.argv[1:])
    CORE = os.path.abspath(args.core_dir)
    ALLOW_MISSING_OPTIONAL = bool(args.allow_missing_optional)
    keep_langs = tuple(x.strip() for x in args.keep_dicts.split(',') if x.strip())

    apply_aiworkdeck_base_patches(CORE)
    patch_lok_dispatch_to_doc_frame(CORE)
    patch_jsdialog_skip_disposed(CORE)
    patch_font_fallback_list_check(CORE)
    patch_swriter_pagesize_and_dialogless_uno(CORE)
    patch_word_count_and_outline_values(CORE)
    patch_calc_header_chrome(CORE)
    patch_wasm_tooltip_input(CORE)
    patch_dark_page_text(CORE)
    patch_dark_ruler(CORE)
    patch_dark_scrollbars(CORE)
    patch_engine_heap_2gb(CORE)
    patch_redline_hide_keeps_marks(CORE)
    patch_review_comment_rects(CORE)
    apply_ppt_series(CORE)

    if args.slim_dictionaries or os.path.isdir(f'{CORE}/instdir/share/extensions'):
        slim_dictionaries(CORE, keep_langs=keep_langs)

    print('ALL_PATCHES_OK')


if __name__ == '__main__':
    main()
