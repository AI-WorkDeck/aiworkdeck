// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { spawnSync } = require('node:child_process')

const REPO_ROOT = path.resolve(__dirname, '..', '..')
const LOWA_DIR = path.join(REPO_ROOT, 'desktop', 'lowa-build')
const APPLY_PATCHES_PY = path.join(LOWA_DIR, 'patches', 'apply-source-patches.py')
const FS_IMAGE_PATCH_PY = path.join(LOWA_DIR, 'patches', 'fs-image-patch.py')
const ELYOFFICE_UPSTREAM_DIR = path.join(LOWA_DIR, 'upstream', 'elyoffice')
const AUDIT_MD = path.join(LOWA_DIR, 'ELYOFFICE_PATCH_AUDIT.md')
const ROOT_UPSTREAM_MD = path.join(REPO_ROOT, 'UPSTREAM.md')

function writeFileEnsured(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true })
  fs.writeFileSync(filePath, content, 'utf8')
}

function createMockLibreOfficeTree(rootDir, { use242Layout = false } = {}) {
  writeFileEnsured(path.join(rootDir, 'vcl/qt5/QtFrame.cxx'), [
    '        else if (nStyle & SalFrameStyleFlags::TOOLTIP)',
    '            aWinFlags = Qt::ToolTip;',
    '        else if (isPopup())',
    '            aWinFlags = Qt::ToolTip | Qt::FramelessWindowHint;',
    '',
  ].join('\n'))
  // Exact changed anchors from core dced3bc711d18407a2cc2400eb46e8261b663d95.
  // This fixture validates patch application, not compiled Calc UI behavior.
  writeFileEnsured(path.join(rootDir, 'sc/source/ui/view/hdrcont.cxx'), [
    '    aNormFont = GetFont();',
    '    const StyleSettings& rStyleSettings = GetSettings().GetStyleSettings();',
    '    aSelLineColor.Merge( COL_BLACK, 0xe0 );        // darken just a little bit',
    '',
  ].join('\n'))

  // Exact dark-page anchors from core dced3bc711d18407a2cc2400eb46e8261b663d95.
  writeFileEnsured(path.join(rootDir, 'vcl/qt5/QtGraphics_Controls.cxx'), [
    '#include <vcl/decoview.hxx>',
    '                m_image->fill(QApplication::palette().color(QPalette::Window).rgb());',
    '                break;',
    '            }',
    '            [[fallthrough]]; // Qt::transparent',
    '            draw(QStyle::CC_ScrollBar, option, m_image.get(), rBackgroundColor,',
    '',
  ].join('\n'))
  writeFileEnsured(path.join(rootDir, 'svtools/source/control/ruler.cxx'), [
    '    const StyleSettings& rStyleSettings = rRenderContext.GetSettings().GetStyleSettings();',
    '    tools::Long    nP1;            // pixel position of Page1',
    '',
  ].join('\n'))
  writeFileEnsured(path.join(rootDir, 'sw/source/core/txtnode/fntcache.cxx'), [
    "        bChgFntColor = COL_AUTO == rFnt.GetColor() || bChgLineColor;",
    "",
    "        if ( bChgFntColor )",
    "        {",
    "            // check if current background has a user defined setting",
    "            std::optional<Color> pCol;",
    "            if (GetFont())",
    "                pCol = GetFont()->GetBackColor();",
    "            if( ! pCol || COL_TRANSPARENT == *pCol )",
    "            {",
    "                const SvxBrushItem* pItem;",
    "                SwRect aOrigBackRect;",
    "                drawinglayer::attribute::SdrAllFillAttributesHelperPtr aFillAttributes;",
    "",
    "                /// OD 21.08.2002",
    "                ///     consider, that [GetBackgroundBrush(...)] can set <pCol>",
    "                ///     - see implementation in /core/layout/paintfrm.cxx",
    "                /// OD 21.08.2002 #99657#",
    "                ///     There is a user defined setting for the background, if there",
    "                ///     is a background brush and its color is *not* \"no fill\"/\"auto fill\".",
    "                if( GetFrame()->GetBackgroundBrush( aFillAttributes, pItem, pCol, aOrigBackRect, false, /*bConsiderTextBox=*/true ) )",
    "                {",
    "                    if (aFillAttributes && aFillAttributes->isUsed())",
    "                    {",
    "                        // First see if fill attributes provide a color.",
    "                        pCol = Color(aFillAttributes->getAverageColor(aGlobalRetoucheColor.getBColor()));",
    "                    }",
    "",
    "                    // If not, then fall back to the old brush item.",
    "                    if ( !pCol )",
    "                    {",
    "                        pCol = pItem->GetColor();",
    "                    }",
    "",
    "                    /// OD 30.08.2002 #99657#",
    "                    /// determined color <pCol> can be <COL_TRANSPARENT>. Thus, check it.",
    "                    if ( *pCol == COL_TRANSPARENT)",
    "                        pCol.reset();",
    "                }",
    "                else",
    "                    pCol.reset();",
    "            }",
    "",
    "            // no user defined color at paragraph or font background",
    "            if ( ! pCol )",
    "                pCol = aGlobalRetoucheColor;",
    "",
    "            if (pVSh && bOutputToWindow)",
    "            {",
    "                // here we determine the preferred window text color for painting",
    "                const SwViewOption* pViewOption = pVSh->GetViewOptions();",
    "                if(pViewOption->IsPagePreview() &&",
    "                        !officecfg::Office::Common::Accessibility::IsForPagePreviews::get())",
    "                    nNewColor = COL_BLACK;",
    "                else",
    "                    // we take the font color from the appearance page",
    "                    nNewColor = pViewOption->GetFontColor();",
    "            }",
    "",
    "            // change painting color depending of dark/bright background",
    "            Color aTmpColor( nNewColor );",
    "            if ( pCol->IsDark() && aTmpColor.IsDark() )",
    "                nNewColor = COL_WHITE;",
    "            else if ( pCol->IsBright() && aTmpColor.IsBright() )",
    "                nNewColor = COL_BLACK;",
    '',
  ].join('\n'))
  writeFileEnsured(path.join(rootDir, 'sc/source/core/data/patattr.cxx'), [
    "            //  use aSysTextColor (black for ScAutoFontColorMode::Print, from style settings otherwise)",
    "            aColor = aSysTextColor;",
    "        }",
    "    }",
    "    aComplexColor.setFinalColor(aColor);",
    '',
  ].join('\n'))

  writeFileEnsured(
    path.join(rootDir, 'solenv/gbuild/platform/EMSCRIPTEN_INTEL_GCC.mk'),
    [
      '# Mock EMSCRIPTEN_INTEL_GCC.mk',
      'gb_EMSCRIPTEN_LDFLAGS += -s TOTAL_MEMORY=1GB',
      'gb_LinkTarget_LDFLAGS += -s EXPORTED_RUNTIME_METHODS=["ClassHandle"$(if $(ENABLE_QT6),$(COMMA)"FS"$(COMMA)"callMain"$(COMMA)"specialHTMLTargets")]',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'desktop/util/Executable_soffice_bin-emscripten-exports'),
    ['#', '_main', '_libreofficekit_hook', '_lok_preinit', '_malloc', '_free', ''].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'vcl/qt5/QtInstance.cxx'),
    [
      '#include <QtWidgets/QApplication>',
      'void QtInstance::AfterAppInit()',
      '{',
      '    QApplication::setLayoutDirection(AllSettings::GetLayoutRTL() ? Qt::RightToLeft',
      ': Qt::LeftToRight);',
      '}',
      '',
    ].join('\n')
  )

  const frmpaintRel = use242Layout
    ? 'sw/source/core/layout/frmpaint.cxx'
    : 'sw/source/core/text/frmpaint.cxx'
  writeFileEnsured(
    path.join(rootDir, frmpaintRel),
    [
      '#include <viewopt.hxx>',
      'void SwExtraPainter::PaintExtra( SwTwips nY, tools::Long nAsc, tools::Long nMax, bool bRed, const OUString* pRedlineText )',
      '{',
      '    Point aTmpPos( m_nX, nY );',
      '    aTmpPos.AdjustY(nAsc );',
      '    if ( pRedlineText )',
      '    {',
      '        Size aSize = pTmpFnt->GetTextSize_( aDrawInf );',
      '        aTmpPos.AdjustX( -(aSize.Width()) - 200 );',
      '    }',
      '}',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'desktop/source/lib/init.cxx'),
    [
      '#include <sfx2/viewsh.hxx>',
      '#include <sfx2/viewfrm.hxx>',
      '#include <sfx2/dispatch.hxx>',
      'static bool doc_iniUnoCommands(LibreOfficeKitDocument* pThis, const char* pCommand)',
      '{',
      '    bool bResult = false;',
      '    if (bNotifyWhenFinished && pDocument->mpCallbackFlushHandlers.count(nView))',
      '    {',
      '        bResult = comphelper::dispatchCommand(aCommand, comphelper::containerToSequence(aPropertyValuesVector),',
      '                new DispatchResultListener(pCommand, pDocument->mpCallbackFlushHandlers[nView],',
      '                                           pDocSh && pDocSh->IsModified()));',
      '    }',
      '    else',
      '        bResult = comphelper::dispatchCommand(aCommand, comphelper::containerToSequence(aPropertyValuesVector));',
      '    {',
      '        updateConfig(OUString(pValue, strlen(pValue), RTL_TEXTENCODING_UTF8));',
      '    }',
      '                                if (x.mOriginalFont.indexOf(\'/\') == -1)',
      '                                    for (const auto &j : x.mUsedFonts)',
      '                                        if (j == x.mOriginalFont ||',
      '                                            j.startsWith(Concat2View(x.mOriginalFont + "/")))',
      '                                            return true;',
      '    return bResult;',
      '}',
      'void CallbackFlushHandler::scheduleFlush()',
      '{',
      '    if (!m_pFlushEvent)',
      '        m_pFlushEvent = Application::PostUserEvent(LINK(this, CallbackFlushHandler, FlushQueue));',
      '}',
      '',
    ].join('\n')
  )

  if (use242Layout) {
    writeFileEnsured(
      path.join(rootDir, 'vcl/jsdialog/executor.cxx'),
      [
        '#include <vcl/jsdialog/executor.hxx>',
        'bool ExecuteAction(const std::string& nWindowId, const OString& rWidget, StringMap& rData)',
        '{',
        '    vcl::Window* pWindow = vcl::Window::FindLOKWindow(std::stoull(nWindowId));',
        '    return pWindow != nullptr;',
        '}',
        '',
      ].join('\n')
    )
    writeFileEnsured(
      path.join(rootDir, 'vcl/source/window/builder.cxx'),
      [
        'void JSDialogNotifyIdle::Invoke()',
        '{',
        '    sendMessage();',
        '}',
        '',
      ].join('\n')
    )
  } else {
    writeFileEnsured(
      path.join(rootDir, 'vcl/jsdialog/jsdialogsender.cxx'),
      [
        'void JSDialogSender::send()',
        '{',
        '    {',
        '        std::scoped_lock aGuard(m_aQueueMutex);',
        '        std::swap(aMessageQueue, m_aMessageQueue);',
        '    }',
        '',
        '    for (auto& rMessage : aMessageQueue)',
        '    {',
        '    }',
        '}',
        '',
      ].join('\n')
    )
  }

  writeFileEnsured(
    path.join(rootDir, 'vcl/source/outdev/font.cxx'),
    [
      'bool OutputDevice::IsFontAvailable(const OUString& rFontName) const',
      '{',
      '    if (rFontName.indexOf(\';\') != -1)',
      '    {',
      '        return rFontName == aUsedFamily;',
      '    }',
      '    return false;',
      '}',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'svx/sdi/svx.sdi'),
    [
      'SvxSizeItem AttributePageSize SID_ATTR_PAGE_SIZE',
      '(',
      '    SvxSizeItem AttributePageSize SID_ATTR_PAGE_SIZE,',
      '    SfxUInt16Item PaperFormat FN_PARAM_1',
      ')',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'sw/sdi/swriter.sdi'),
    [
      'SfxVoidItem InsertCaptionDialog FN_INSERT_CAPTION',
      '()',
      'SfxVoidItem InsertMultiIndex FN_INSERT_MULTI_TOX',
      '()',
      'SfxVoidItem InsertObjectStarMath FN_INSERT_SMA',
      '()',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'sw/source/uibase/shells/textidx.cxx'),
    [
      'void SwTextShell::ExecIdx(SfxRequest const& rReq)',
      '{',
      '    switch (rReq.GetSlot())',
      '    {',
      '        case FN_INSERT_MULTI_TOX:',
      '        {',
      '            break;',
      '        }',
      '    }',
      '}',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'sw/source/uibase/shells/textsh.cxx'),
    [
      'void SwTextShell::ExecInsert(SfxRequest &rReq)',
      '{',
      '    switch (rReq.GetSlot())',
      '    {',
      '    case FN_INSERT_SMA:',
      '        {',
      '            break;',
      '        }',
      '    }',
      '}',
      '',
    ].join('\n')
  )

  writeFileEnsured(
    path.join(rootDir, 'sw/source/uibase/uno/loktxdoc.cxx'),
    [
      '/// Implements getCommandValues(".uno:Sections").',
      'void GetSections(tools::JsonWriter& rJsonWriter, SwDocShell* pDocShell)',
      '{',
      '}',
      'void SwXTextDocument::getCommandValues(tools::JsonWriter& rJsonWriter, std::string_view rCommand)',
      '{',
      '    if (false) {}',
      '    else if (o3tl::starts_with(rCommand, ".uno:Layout"sv))',
      '    {',
      '        GetLayout(rJsonWriter, m_pDocShell);',
      '    }',
      '}',
      '',
    ].join('\n')
  )

  // r14 (dev-board#2210): anchors of the mark-keeping patch (record in CopyToSection, restore in MoveFromSection)
  writeFileEnsured(path.join(rootDir, 'sw/source/core/doc/docredln.cxx'), "#include <algorithm>\n#include <limits>\n#include <utility>\n\nSwRangeRedline::~SwRangeRedline()\n{\n}\n\nvoid SwRangeRedline::CopyToSection()\n{\n    if( m_oContentSect )\n        return;\n\n    auto [pStt, pEnd] = StartEnd(); // SwPosition*\n}\n\nvoid SwRangeRedline::MoveFromSection(size_t nMyPos)\n{\n    if( m_oContentSect )\n    {\n        for( auto& pItem : aBeforeArr )\n            *pItem = *Start();\n        for( auto& pItem : aBehindArr )\n            *pItem = *End();\n    }\n    else\n        InvalidateRange(Invalidation::Add);\n}\n")

  // Mock instdir/share/extensions for slim_dictionaries verification
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-en/en_US.aff'), 'SET UTF-8\n')
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-en/Lightproof.py'), 'import uno\n')
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-en/Lightproof.components'), '<components/>\n')
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-en/pythonpath/lightproof_en.py'), 'pkg="en"\n')
  writeFileEnsured(
    path.join(rootDir, 'instdir/share/extensions/dict-en/META-INF/manifest.xml'),
    [
      '<manifest:manifest>',
      '  <manifest:file-entry manifest:full-path="Lightproof.components" manifest:media-type="application/vnd.sun.star.uno-components"/>',
      '  <manifest:file-entry manifest:full-path="dialog/OptionsDialog.xcs" manifest:media-type="application/vnd.sun.star.configuration-schema"/>',
      '  <manifest:file-entry manifest:full-path="en_US.aff" manifest:media-type="application/octet-stream"/>',
      '</manifest:manifest>',
      '',
    ].join('\n')
  )
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-fr/fr.dic'), 'bonjour\n')
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-de/de.dic'), 'hallo\n')
  writeFileEnsured(path.join(rootDir, 'instdir/share/extensions/dict-zh-CN/zh_CN.dic'), '你好\n')
}

function snapshotFiles(rootDir) {
  const out = new Map()
  function walk(dir) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name)
      if (entry.isDirectory()) {
        walk(full)
      } else {
        out.set(path.relative(rootDir, full), fs.readFileSync(full, 'utf8'))
      }
    }
  }
  walk(rootDir)
  return out
}

test('audit document, root UPSTREAM.md, and curated ElyOffice patch archive exist with required provenance', () => {
  assert.ok(fs.existsSync(AUDIT_MD), 'ELYOFFICE_PATCH_AUDIT.md must exist')
  assert.ok(fs.existsSync(ROOT_UPSTREAM_MD), 'root UPSTREAM.md must exist')
  assert.ok(fs.existsSync(ELYOFFICE_UPSTREAM_DIR), 'upstream/elyoffice directory must exist')

  const auditText = fs.readFileSync(AUDIT_MD, 'utf8')
  assert.match(auditText, /0d991e1c715859abd1282981fd46989e7e2319c7/)
  assert.match(auditText, /0001-/)
  assert.match(auditText, /0051-/)
  assert.match(auditText, /Tier A/)
  assert.match(auditText, /Tier B/)

  const upstreamText = fs.readFileSync(ROOT_UPSTREAM_MD, 'utf8')
  assert.match(upstreamText, /0d991e1c715859abd1282981fd46989e7e2319c7/)
  assert.match(upstreamText, /AGPL-3\.0-or-later/)
  assert.match(upstreamText, /distro\/allotropia\/zeta-24-2/)

  const patchFiles = fs.readdirSync(ELYOFFICE_UPSTREAM_DIR).filter((f) => f.endsWith('.patch')).sort()
  const expectedPrefixes = [
    '0002-',
    '0005-',
    '0006-',
    '0008-',
    '0009-',
    '0010-',
    '0011-',
    '0013-',
    '0043-',
    '0045-',
    '0048-',
    '0049-',
    '0050-',
    '0051-',
  ]
  assert.equal(patchFiles.length, expectedPrefixes.length)
  for (let i = 0; i < expectedPrefixes.length; i++) {
    assert.ok(
      patchFiles[i].startsWith(expectedPrefixes[i]),
      `Expected patch ${patchFiles[i]} to start with ${expectedPrefixes[i]}`
    )
  }
})

// Windows checkouts give the mock tree CRLF line endings; the anchors below are written with LF.
const readLf = (file) => fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n')

// These anchor-only fixtures cover the common patches, not the complete PPT source tree.
// Keep that boundary explicit while proving main still calls the mandatory PPT step.
function runCommonPatches(core, args = []) {
  const code = [
    'import os, runpy, sys',
    'from unittest.mock import Mock, patch',
    'main = runpy.run_path(sys.argv[1])["main"]',
    'ppt = Mock()',
    'with patch.dict(main.__globals__, {"apply_ppt_series": ppt}):',
    '    main(sys.argv[2:])',
    'ppt.assert_called_once_with(os.path.abspath(sys.argv[2]))',
  ].join('\n')
  return spawnSync('python3', ['-c', code, APPLY_PATCHES_PY, core, ...args], { encoding: 'utf8' })
}

test('common C++ kernel and dictionary patches apply cleanly and are strictly idempotent', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-lowa-patches-'))
  try {
    createMockLibreOfficeTree(tmpDir)

    const run1 = runCommonPatches(tmpDir, ['--slim-dictionaries', '--keep-dicts=en,zh'])
    assert.equal(run1.status, 0, `First run failed:\n${run1.stderr}\n${run1.stdout}`)

    // Verify key anchors in patched files
    const gbuildMk = readLf(path.join(tmpDir, 'solenv/gbuild/platform/EMSCRIPTEN_INTEL_GCC.mk'))
    assert.match(gbuildMk, /"ClassHandle"\$\(COMMA\)"FS"\$\(COMMA\)"callMain"\$\(COMMA\)"specialHTMLTargets"\]/)
    // A1 (dev-board#1939): fixed 2 GB heap (not more: >2 GB turns on unsigned-pointer mode) and the sbrk export
    assert.match(gbuildMk, /^gb_EMSCRIPTEN_LDFLAGS \+= -s TOTAL_MEMORY=2GB$/m)
    assert.equal(gbuildMk.split('--emit-symbol-map').length - 1, 1)
    assert.doesNotMatch(gbuildMk, /TOTAL_MEMORY=1GB|ALLOW_MEMORY_GROWTH/)
    const exportsList = readLf(path.join(tmpDir, 'desktop/util/Executable_soffice_bin-emscripten-exports'))
    assert.equal(exportsList.split('\n').filter((l) => l === '_emscripten_get_sbrk_ptr').length, 1)

    const qtInstanceCxx = readLf(path.join(tmpDir, 'vcl/qt5/QtInstance.cxx'))
    assert.match(qtInstanceCxx, /AAA-CJK\.ttc/)

    const qtFrameCxx = readLf(path.join(tmpDir, 'vcl/qt5/QtFrame.cxx'))
    assert.match(qtFrameCxx, /SalFrameStyleFlags::TOOLTIP\)\n        \{\n            aWinFlags = Qt::ToolTip;\n            if \(QGuiApplication::platformName\(\) == "wasm"\)\n                aWinFlags \|= Qt::WindowTransparentForInput;/)
    assert.match(qtFrameCxx, /else if \(isPopup\(\)\)\n            aWinFlags = Qt::ToolTip \| Qt::FramelessWindowHint;/)
    assert.equal(qtFrameCxx.match(/WindowTransparentForInput/g).length, 1)

    const frmpaintCxx = readLf(path.join(tmpDir, 'sw/source/core/text/frmpaint.cxx'))
    assert.match(frmpaintCxx, /FindTabFrame\(\)/)
    assert.match(frmpaintCxx, /GetExternalReviewWidth\(\)/)

    const initCxx = readLf(path.join(tmpDir, 'desktop/source/lib/init.cxx'))
    assert.match(initCxx, /GetViewFrame\(\)\.GetFrame\(\)\.GetFrameInterface\(\)/)
    assert.match(initCxx, /strcmp\(pOption, "author"\) == 0/)
    assert.match(initCxx, /GetEnglishSearchFontName/)

    const senderCxx = readLf(path.join(tmpDir, 'vcl/jsdialog/jsdialogsender.cxx'))
    assert.match(senderCxx, /m_aNotifierWindow->isDisposed\(\)/)

    const fontCxx = readLf(path.join(tmpDir, 'vcl/source/outdev/font.cxx'))
    assert.match(fontCxx, /GetEnglishSearchFontName/)

    const svxSdi = readLf(path.join(tmpDir, 'svx/sdi/svx.sdi'))
    assert.match(svxSdi, /SvxPageItem AttributePage SID_ATTR_PAGE/)

    const swriterSdi = readLf(path.join(tmpDir, 'sw/sdi/swriter.sdi'))
    assert.match(swriterSdi, /SfxStringItem Category FN_PARAM_1/)
    assert.match(swriterSdi, /SfxStringItem Title FN_PARAM_1/)
    assert.match(swriterSdi, /SfxStringItem Formula FN_PARAM_1/)

    const loktxdocCxx = readLf(path.join(tmpDir, 'sw/source/uibase/uno/loktxdoc.cxx'))
    assert.match(loktxdocCxx, /void GetWordCount\(/)
    assert.match(loktxdocCxx, /void GetOutline\(/)

    // The embedded C++ palette must remain in sync with the product tokens.
    const header = readLf(path.join(tmpDir, 'sc/source/ui/view/hdrcont.cxx'))
    const roles = JSON.parse(fs.readFileSync(path.join(REPO_ROOT, 'design/tokens/awd-palette.json'), 'utf8')).roles
    const roleBySetter = { FaceColor: 'bg', ButtonTextColor: 'text-2', DarkShadowColor: 'border', AccentColor: 'accent', HighlightColor: 'accent-text' }
    for (const [setter, role] of Object.entries(roleBySetter)) {
      const colors = header.match(new RegExp(`Set${setter}\\(bHeaderDark \\? Color\\(0x([A-Fa-f0-9]{6})\\) : Color\\(0x([A-Fa-f0-9]{6})\\)\\)`))
      assert.ok(colors, `${setter} must have explicit light and dark colors`)
      assert.equal('#' + colors[1], roles.dark[role])
      assert.equal('#' + colors[2], roles.light[role])
    }
    const selectedText = header.match(/SetHighlightTextColor\(Color\(0x([A-Fa-f0-9]{6})\)\)/)
    assert.equal('#' + selectedText[1], roles.light['text-on-accent'])
    assert.equal('#' + selectedText[1], roles.dark['text-on-accent'])

    const fntcache = readLf(path.join(tmpDir, 'sw/source/core/txtnode/fntcache.cxx'))
    assert.match(fntcache, /const bool bDarkExplicit = !bChgFntColor && pVSh && bOutputToWindow\n            && aGlobalRetoucheColor\.IsDark\(\) && rFnt\.GetColor\(\)\.GetLuminance\(\) < 64;/)
    assert.match(fntcache, /if \( bChgFntColor \|\| bDarkExplicit \)/)
    assert.match(fntcache, /if \(bDarkExplicit\)\n            \{\n                if \(pCol->IsDark\(\)\)/)
    const patattr = readLf(path.join(tmpDir, 'sc/source/core/data/patattr.cxx'))
    assert.match(patattr, /else if \(eAutoMode == ScAutoFontColorMode::Display && aColor\.GetLuminance\(\) < 64\)/)

    const ruler = readLf(path.join(tmpDir, 'svtools/source/control/ruler.cxx'))
    assert.match(ruler, /GetColorValue\(svtools::APPBACKGROUND\)\.nColor\.IsDark\(\)/)
    assert.match(ruler, /const StyleSettings& rStyleSettings = maVirDev->GetSettings\(\)\.GetStyleSettings\(\);/)
    const rulerRoles = JSON.parse(fs.readFileSync(path.join(REPO_ROOT, 'design/tokens/awd-palette.json'), 'utf8')).roles.dark
    for (const [setter, role] of Object.entries({ WindowColor: 'surface', DialogColor: 'bg', ShadowColor: 'border', DarkShadowColor: 'text-2', WorkspaceColor: 'canvas' })) {
      const m = ruler.match(new RegExp(`Set${setter}\\(Color\\(0x([A-Fa-f0-9]{6})\\)\\)`))
      assert.ok(m, setter)
      assert.equal('#' + m[1], rulerRoles[role])
    }

    const qtControls = readLf(path.join(tmpDir, 'vcl/qt5/QtGraphics_Controls.cxx'))
    assert.match(qtControls, /#include <vcl\/settings\.hxx>/)
    assert.equal(qtControls.match(/MiscSettings::GetAppColorMode\(\) == 2/g).length, 2)

    // Verify instdir dictionary slimming & Lightproof removal
    assert.ok(fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-en/en_US.aff')))
    assert.ok(fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-zh-CN/zh_CN.dic')))
    assert.ok(!fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-fr')))
    assert.ok(!fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-de')))
    assert.ok(!fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-en/Lightproof.py')))
    assert.ok(!fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-en/Lightproof.components')))
    assert.ok(!fs.existsSync(path.join(tmpDir, 'instdir/share/extensions/dict-en/pythonpath')))
    const manifestXml = fs.readFileSync(
      path.join(tmpDir, 'instdir/share/extensions/dict-en/META-INF/manifest.xml'),
      'utf8'
    )
    assert.doesNotMatch(manifestXml, /Lightproof\.components/)
    assert.match(manifestXml, /en_US\.aff/)

    // r14: boundaries are recorded before the copy into the hidden section and restored after the move back
    const redln = readLf(path.join(tmpDir, 'sw/source/core/doc/docredln.cxx'))
    assert.equal(redln.split('lcl_awdRecordMarks( this, GetDoc(), *pStt, *pEnd ); // AWD dev-board#2210').length, 2)
    assert.equal(redln.split('lcl_awdRestoreMarks( this, rDoc, *Start() ); // AWD dev-board#2210').length, 2)
    assert.equal(redln.split('lcl_awdKept().erase(this); // AWD dev-board#2210').length, 2)
    assert.ok(redln.indexOf('lcl_awdRecordMarks( this') > redln.indexOf('void SwRangeRedline::CopyToSection()'))
    assert.doesNotMatch(redln, /MoveToSection/)
    assert.match(redln, /#include <unordered_map>/)
    assert.match(redln, /#include <annotationmark\.hxx>/)

    const afterRun1 = snapshotFiles(tmpDir)

    // Run a second time to verify strict idempotency
    const run2 = runCommonPatches(tmpDir, ['--slim-dictionaries', '--keep-dicts=en,zh'])
    assert.equal(run2.status, 0, `Second run failed:\n${run2.stderr}\n${run2.stdout}`)

    const afterRun2 = snapshotFiles(tmpDir)
    assert.deepEqual(afterRun2, afterRun1, 'Second run must be a strict no-op')
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  }
})

test('apply-source-patches.py also supports LibreOffice 24.2 file paths (layout/frmpaint.cxx, executor.cxx, builder.cxx)', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-lowa-patches-242-'))
  try {
    createMockLibreOfficeTree(tmpDir, { use242Layout: true })

    const run1 = runCommonPatches(tmpDir)
    assert.equal(run1.status, 0, `24.2 layout run failed:\n${run1.stderr}\n${run1.stdout}`)

    const frmpaint = fs.readFileSync(path.join(tmpDir, 'sw/source/core/layout/frmpaint.cxx'), 'utf8')
    assert.match(frmpaint, /FindTabFrame\(\)/)

    const executor = fs.readFileSync(path.join(tmpDir, 'vcl/jsdialog/executor.cxx'), 'utf8')
    assert.match(executor, /pWindow->isDisposed\(\)/)

    const builder = fs.readFileSync(path.join(tmpDir, 'vcl/source/window/builder.cxx'), 'utf8')
    assert.match(builder, /m_aNotifierWindow->isDisposed\(\)/)
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  }
})

test('PPT series uses real git apply in order and rejects missing, changed or repeated input', () => {
  const names = ['0001-master-layouts-upstream.patch', '0002-custom-prompts-upstream.patch',
    '0003-prompt-display-upstream.patch', '0004-template-ownership-upstream.patch',
    '0007-ppt-review-fallback.patch', '0008-ppt-new-autolayout.patch',
    '0009-ppt-placeholder-reference-id.patch', '0010-ppt-prototypes-layout-order-names.patch']
  for (const fault of ['none', 'missing', 'changed']) {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-lowa-ppt-series-'))
    try {
      const script = path.join(tmpDir, 'apply-source-patches.py')
      fs.copyFileSync(APPLY_PATCHES_PY, script)
      const core = path.join(tmpDir, 'core')
      writeFileEnsured(path.join(core, 'fixture.txt'), 'step0\n')
      for (const [i, name] of names.entries()) {
        // Each patch requires the previous one; a reordered or skipped step cannot pass.
        const patch = ['diff --git a/fixture.txt b/fixture.txt', '--- a/fixture.txt',
          '+++ b/fixture.txt', '@@ -1 +1 @@', `-step${i}`, `+step${i + 1}`, ''].join('\n')
        writeFileEnsured(path.join(tmpDir, 'ppt-2899', name), patch)
      }
      const fourth = path.join(tmpDir, 'ppt-2899', names[3])
      if (fault === 'missing') fs.unlinkSync(fourth)
      if (fault === 'changed') fs.writeFileSync(fourth, fs.readFileSync(fourth, 'utf8').replace('-step3', '-unexpected'))
      const run = () => spawnSync('python3', ['-c',
        'import runpy, sys; runpy.run_path(sys.argv[1])["apply_ppt_series"](sys.argv[2])',
        script, core], { encoding: 'utf8' })
      const result = run()
      if (fault === 'none') {
        assert.equal(result.status, 0, result.stderr)
        assert.equal(readLf(path.join(core, 'fixture.txt')), 'step8\n')
        assert.deepEqual(result.stdout.replace(/\r\n/g, '\n').trim().split('\n'), names.map(name => 'OK ppt-2899 ' + name))
        assert.notEqual(run().status, 0, 'repeated series must fail')
        assert.equal(readLf(path.join(core, 'fixture.txt')), 'step8\n')
      } else {
        assert.notEqual(result.status, 0, fault + ' patch must fail')
        assert.equal(readLf(path.join(core, 'fixture.txt')), 'step3\n', 'stop before any later patch')
      }
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true })
    }
  }
})

test('Calc header patch rejects a missing target or changed upstream font anchor', () => {
  for (const missing of [true, false]) {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-lowa-calc-drift-'))
    try {
      createMockLibreOfficeTree(tmpDir)
      const header = path.join(tmpDir, 'sc/source/ui/view/hdrcont.cxx')
      if (missing) fs.unlinkSync(header)
      else fs.writeFileSync(header, fs.readFileSync(header, 'utf8').replace('aNormFont = GetFont();', 'aNormFont = GetControlFont();'))
      const result = spawnSync('python3', [APPLY_PATCHES_PY, tmpDir], { encoding: 'utf8' })
      assert.notEqual(result.status, 0)
      assert.match(result.stdout, /FAIL Calc header UI font:/)
      assert.doesNotMatch(result.stdout, /ALL_PATCHES_OK/)
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true })
    }
  }
})

test('WASM tooltip patch rejects changed or duplicated tooltip anchors', () => {
  for (const duplicate of [false, true]) {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-lowa-tooltip-drift-'))
    try {
      createMockLibreOfficeTree(tmpDir)
      const target = path.join(tmpDir, 'vcl/qt5/QtFrame.cxx')
      const source = fs.readFileSync(target, 'utf8')
      const invalid = duplicate ? source + source : source.replace('SalFrameStyleFlags::TOOLTIP', 'SalFrameStyleFlags::FLOAT')
      fs.writeFileSync(target, invalid)
      const result = spawnSync('python3', [APPLY_PATCHES_PY, tmpDir], { encoding: 'utf8' })
      assert.notEqual(result.status, 0)
      assert.match(result.stdout, /FAIL WASM tooltip input transparency:/)
      assert.equal(fs.readFileSync(target, 'utf8'), invalid)
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true })
    }
  }
})

test('fs-image-patch.py strips Lightproof.py and non-zh/en dicts while preserving dict-en, zh-CN langpack, and exact byte offsets', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-fs-image-'))
  try {
    // 1. Create a mock CustomTarget_emscripten_fs_image.mk
    const mkPath = path.join(tmpDir, 'static', 'CustomTarget_emscripten_fs_image.mk')
    writeFileEnsured(
      mkPath,
      [
        'gb_emscripten_fs_image_files := \\',
        '    $(INSTROOT)/share/registry/main.xcd',
        'endif # !ENABLE_WASM_STRIP_CHART',
        '',
      ].join('\n')
    )

    // 2. Create a mock soffice.data + soffice.data.js.metadata + soffice.js.metadata
    const entries = [
      {
        filename: '/instdir/share/extensions/dict-en/en_US.aff',
        payload: Buffer.from('SET UTF-8\nTRY esianrtolcdugmphbyfvkwzESIANRTOLCDUGMPHBYFVKWZ\n', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/share/extensions/dict-en/Lightproof.py',
        payload: Buffer.from('# Lightproof Python grammar checker (broken in WASM)\nimport uno\n', 'utf8'),
        mustKeep: false,
      },
      {
        filename: '/instdir/share/extensions/dict-en/Lightproof.components',
        payload: Buffer.from('<components><component loader="com.sun.star.loader.Python"/></components>', 'utf8'),
        mustKeep: false,
      },
      {
        filename: '/instdir/share/extensions/dict-en/pythonpath/lightproof_en.py',
        payload: Buffer.from('pkg = "en"\n', 'utf8'),
        mustKeep: false,
      },
      {
        filename: '/instdir/share/extensions/dict-fr/fr.dic',
        payload: Buffer.from('100\nbonjour\nmonde\n', 'utf8'),
        mustKeep: false,
      },
      {
        filename: '/instdir/share/extensions/dict-de/de_DE_frami.dic',
        payload: Buffer.from('100\nHallo\nWelt\n', 'utf8'),
        mustKeep: false,
      },
      {
        filename: '/instdir/share/extensions/dict-zh-CN/zh_CN.dic',
        payload: Buffer.from('你好\n世界\n', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/share/registry/Langpack-zh-CN.xcd',
        payload: Buffer.from('<oor:data xmlns:oor="http://openoffice.org/2001/registry">zh-CN</oor:data>', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/share/registry/ZZZ-aiworkdeck-locale-zh-CN.xcd',
        payload: Buffer.from('<oor:data>ooLocale=zh-CN</oor:data>', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/program/resource/zh_CN/LC_MESSAGES/sw.mo',
        payload: Buffer.from('\xde\x12\x04\x95\x00\x00\x00\x00zh_CN_sw_mo_catalog', 'binary'),
        mustKeep: true,
      },
      {
        // E1: zh-TW (Traditional) UI catalogs and registry ship alongside zh-CN
        filename: '/instdir/share/registry/Langpack-zh-TW.xcd',
        payload: Buffer.from('<oor:data xmlns:oor="http://openoffice.org/2001/registry">zh-TW</oor:data>', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/program/resource/zh_TW/LC_MESSAGES/sw.mo',
        payload: Buffer.from('\xde\x12\x04\x95\x00\x00\x00\x00zh_TW_sw_mo_catalog', 'binary'),
        mustKeep: true,
      },
      {
        filename: '/instdir/share/fonts/truetype/LiberationSans-Regular.ttf',
        payload: Buffer.from('TTF_LIBERATION_SANS', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/share/fonts/truetype/opens___.ttf',
        payload: Buffer.from('TTF_OPENSYMBOL', 'utf8'),
        mustKeep: true,
      },
      {
        filename: '/instdir/share/fonts/truetype/LinLibertine_R.ttf',
        payload: Buffer.from('TTF_LINLIBERTINE_BLOATED', 'utf8'),
        mustKeep: false,
      },
    ]

    const chunks = []
    const metaFiles = []
    let cursor = 0
    for (const item of entries) {
      const start = cursor
      const end = start + item.payload.length
      chunks.push(item.payload)
      metaFiles.push({ filename: item.filename, start, end })
      cursor = end
    }

    const dataPath = path.join(tmpDir, 'soffice.data')
    const dataMetaPath = path.join(tmpDir, 'soffice.data.js.metadata')
    const jsMetaPath = path.join(tmpDir, 'soffice.js.metadata')

    fs.writeFileSync(dataPath, Buffer.concat(chunks))
    const initialMetaJson = JSON.stringify({
      files: metaFiles,
      remote_package_size: cursor,
    })
    fs.writeFileSync(dataMetaPath, initialMetaJson, 'utf8')
    fs.writeFileSync(jsMetaPath, initialMetaJson, 'utf8')

    // First run
    const run1 = spawnSync('python3', [FS_IMAGE_PATCH_PY, tmpDir], { encoding: 'utf8' })
    assert.equal(run1.status, 0, `fs-image-patch first run failed:\n${run1.stderr}\n${run1.stdout}`)

    // Check CustomTarget_emscripten_fs_image.mk
    const mkPatched = fs.readFileSync(mkPath, 'utf8')
    assert.match(mkPatched, /ZZZ-aiworkdeck-locale-zh-CN\.xcd/)
    assert.match(mkPatched, /Langpack-zh-TW\.xcd[\s\S]*resource\/zh_TW\/LC_MESSAGES/)
    assert.doesNotMatch(mkPatched, /ZZZ-aiworkdeck-locale-zh-TW/)
    assert.match(mkPatched, /filter-out[\s\S]*%\/Lightproof\.py/)

    // Check repacked soffice.data and metadata
    const repackedData = fs.readFileSync(dataPath)
    const updatedMeta = JSON.parse(fs.readFileSync(dataMetaPath, 'utf8'))
    const updatedJsMeta = JSON.parse(fs.readFileSync(jsMetaPath, 'utf8'))
    assert.deepEqual(updatedMeta, updatedJsMeta)

    const expectedKept = entries.filter((e) => e.mustKeep)
    assert.equal(updatedMeta.files.length, expectedKept.length)
    assert.equal(updatedMeta.remote_package_size, repackedData.length)

    let expectedCursor = 0
    for (let i = 0; i < expectedKept.length; i++) {
      const expected = expectedKept[i]
      const actualEntry = updatedMeta.files[i]
      assert.equal(actualEntry.filename, expected.filename)
      assert.equal(actualEntry.start, expectedCursor)
      assert.equal(actualEntry.end, expectedCursor + expected.payload.length)
      const actualSlice = repackedData.subarray(actualEntry.start, actualEntry.end)
      assert.deepEqual(actualSlice, expected.payload, `Payload mismatch for ${expected.filename}`)
      expectedCursor = actualEntry.end
    }
    assert.equal(expectedCursor, repackedData.length)

    // Ensure stripped entries are gone
    const keptNames = new Set(updatedMeta.files.map((f) => f.filename))
    assert.ok(!keptNames.has('/instdir/share/extensions/dict-en/Lightproof.py'))
    assert.ok(!keptNames.has('/instdir/share/extensions/dict-en/Lightproof.components'))
    assert.ok(!keptNames.has('/instdir/share/extensions/dict-en/pythonpath/lightproof_en.py'))
    assert.ok(!keptNames.has('/instdir/share/extensions/dict-fr/fr.dic'))
    assert.ok(!keptNames.has('/instdir/share/extensions/dict-de/de_DE_frami.dic'))
    assert.ok(keptNames.has('/instdir/share/extensions/dict-en/en_US.aff'))
    assert.ok(keptNames.has('/instdir/share/extensions/dict-zh-CN/zh_CN.dic'))
    assert.ok(keptNames.has('/instdir/share/registry/Langpack-zh-CN.xcd'))
    assert.ok(keptNames.has('/instdir/program/resource/zh_CN/LC_MESSAGES/sw.mo'))
    assert.ok(keptNames.has('/instdir/share/registry/Langpack-zh-TW.xcd'))
    assert.ok(keptNames.has('/instdir/program/resource/zh_TW/LC_MESSAGES/sw.mo'))

    // Second run must be idempotent
    const run2 = spawnSync('python3', [FS_IMAGE_PATCH_PY, tmpDir], { encoding: 'utf8' })
    assert.equal(run2.status, 0, `fs-image-patch second run failed:\n${run2.stderr}\n${run2.stdout}`)
    assert.deepEqual(fs.readFileSync(dataPath), repackedData)
    assert.equal(fs.readFileSync(dataMetaPath, 'utf8'), JSON.stringify(updatedMeta))
    assert.equal(fs.readFileSync(mkPath, 'utf8'), mkPatched)
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  }
})

// r14 (dev-board#2199): AwdReviewGeometry reports each ranged comment's line rectangles.
test('review geometry comment rects: inserted once into the review geometry, idempotent', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-lowa-2199-'))
  try {
    const cxx = path.join(tmp, 'sw/source/uibase/uno/unotxvw.cxx')
    fs.mkdirSync(path.dirname(cxx), { recursive: true })
    fs.writeFileSync(cxx, [
      'void lcl_WriteReviewRect(tools::JsonWriter& rJson, const SwRect& rRect)',
      '{',
      '}',
      '',
      'OUString lcl_ReadReviewGeometry(SwView& rView)',
      '{',
      '    aJson.put("unit", "twip");',
      '                lcl_WriteReviewAnchor(aJson, rShell, aPosition, aPosition, pMark);',
      '            }',
      '}',
      '',
    ].join('\n'))
    const run = () => spawnSync('python3', ['-B', '-c', // -B: no __pycache__ next to the script
      'import importlib.util,sys; s=importlib.util.spec_from_file_location("p", sys.argv[1]); m=importlib.util.module_from_spec(s); s.loader.exec_module(m); m.patch_review_comment_rects(sys.argv[2])',
      APPLY_PATCHES_PY, tmp], { encoding: 'utf8' })
    const r1 = run()
    assert.equal(r1.status, 0, r1.stderr + r1.stdout)
    const once = fs.readFileSync(cxx, 'utf8')
    assert.equal(once.split('void lcl_WriteReviewRangeRects(').length, 2)
    assert.ok(once.indexOf('void lcl_WriteReviewRangeRects(') < once.indexOf('OUString lcl_ReadReviewGeometry('))
    assert.match(once, /if \(pMark && pMark->IsExpanded\(\)\) \/\/ AWD dev-board#2199\r?\n\s+lcl_WriteReviewRangeRects\(aJson, rShell, pMark->GetMarkStart\(\), pMark->GetMarkEnd\(\)\);/)
    assert.match(once, /aCursor\.FillRects\(\);/)
    assert.equal(once.split('aJson.put("commentRects", true);').length, 2)
    const r2 = run()
    assert.equal(r2.status, 0, r2.stderr + r2.stdout)
    assert.equal(fs.readFileSync(cxx, 'utf8'), once, 'second run must be a no-op')
  } finally { fs.rmSync(tmp, { recursive: true, force: true }) }
})
