// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Fetch the LOWA (LibreOffice WASM) runtime + an OFL CJK font into the editor
// bundle, so the packaged desktop app renders Chinese documents OFFLINE without
// reaching cdn.zetaoffice.net at runtime (Epic #43, Track A).
//
// WHY bake instead of proxy: desktop/main/zetaoffice-server.js used to proxy
// every /lowa/* request to the CDN on demand, so a first render needed network
// and the CDN being up. This script downloads the runtime at BUILD time into
// frontend/dist/zetaoffice/lowa/; the server now serves those local files first
// and only falls back to the CDN proxy for anything not bundled. It also bakes a
// deterministic OFL-licensed CJK font (Noto Sans SC) as cjk.ttc, replacing the
// previous best-effort copy of whatever system font the CI runner happened to
// have (non-deterministic, and absent offline).
//
// CONTENT-ENCODING: the CDN serves soffice.wasm and soffice.data pre-compressed
// with Brotli (content-encoding: br) and ignores Accept-Encoding: identity — the
// bytes on the wire ARE brotli. The old proxy "just worked" because it forwarded
// content-encoding and the browser decompressed. We keep that: the br files are
// stored as received (also keeps the bundle ~53 MB instead of ~165 MB raw) and a
// sidecar lowa/.encodings.json records the encoding to REPLAY when serving each
// file, so zetaoffice-server.js sets Content-Encoding correctly. The sidecar is
// written from the encoding ACTUALLY received per file (not hardcoded), so a
// self-hosted engine shipped as raw bytes (identity) records no encoding and the
// server serves it as plain wasm/data. The decoded-content magic check below is
// what catches truncation / HTML error bodies / corrupt brotli.
//
// SOURCE (self-hosting a custom-built LOWA): LOWA_BASE_URL overrides where the 4
// runtime files (soffice.js/.wasm/.data/.data.js.metadata) come from. Default is
// the ZetaOffice CDN, so the build is byte-for-byte unchanged when it's unset.
// Set it to self-host a LOWA you built yourself (e.g. one compiled --with-lang to
// include zh-CN — issue #66). The base may be:
//   - an https/http URL  (e.g. an Aliyun OSS bucket: https://<bucket>.oss-<region>.aliyuncs.com/lowa/)
//   - a file:// directory (e.g. file:///abs/path/to/lowa-build-output/  — verify locally first)
// A self-built soffice.data/.wasm is usually raw bytes (identity); that's fine —
// the encoding is detected per file and the server serves identity as-is. The CJK
// font (cjk.ttc) is unaffected by LOWA_BASE_URL; it always comes from FONT_URL.
// See desktop/scripts/lowa-selfhost.md for the end-to-end self-hosting flow.
//
// Targets (under the dedicated Vite build output, dist/zetaoffice/, which
// electron-builder ships via extraResources — package.json):
//   dist/zetaoffice/lowa/soffice.js
//   dist/zetaoffice/lowa/soffice.wasm                (brotli)
//   dist/zetaoffice/lowa/soffice.data                (brotli)
//   dist/zetaoffice/lowa/soffice.data.js.metadata
//   dist/zetaoffice/lowa/.encodings.json             (sidecar: { file: encoding })
//   dist/zetaoffice/cjk.ttc          (Noto Sans SC Regular, OFL — content is OTF;
//                                      the .ttc name matches editor-main.js's font
//                                      default and fontconfig sniffs by content)
//   dist/zetaoffice/cjk-serif.otf    (Noto Serif SC Regular, OFL — 宋体类映射目标)
//   dist/zetaoffice/cjk-kai.ttf      (LXGW WenKai / 霞鹜文楷 Regular, OFL — 楷体类)
//   dist/zetaoffice/cjk-fangsong.ttf (Zhuque Fangsong / 朱雀仿宋 Regular, OFL — 仿宋类)
//   dist/zetaoffice/cjk-kr.otf       (Noto Sans KR Regular, OFL — 韩文黑体/无衬线回退)
//   dist/zetaoffice/cjk-kr-serif.otf (Noto Serif KR Regular, OFL — 韩文明朝/衬线回退)
//   dist/zetaoffice/cjk-thai.ttf     (Noto Sans Thai Regular, OFL — 泰语无衬线)
//   dist/zetaoffice/cjk-thai-serif.ttf (Noto Serif Thai Regular, OFL — 泰语衬线)
//   dist/zetaoffice/cjk-khmer.ttf    (Noto Sans Khmer Regular, OFL — 柬埔寨高棉语)
//   dist/zetaoffice/cjk-lao.ttf      (Noto Sans Lao Regular, OFL — 老挝语)
//   dist/zetaoffice/cjk-myanmar.ttf  (Noto Sans Myanmar Regular, OFL — 缅甸语)
//   dist/zetaoffice/cjk-arabic.ttf   (Noto Sans Arabic Regular, OFL — 阿拉伯语)
//   dist/zetaoffice/cjk-devanagari.ttf (Noto Sans Devanagari Regular, OFL — 印地语/天城文)
//
// Usage:  node desktop/scripts/fetch-lowa-assets.js   (idempotent; keeps a file
//         that already validates). Runs in CI before electron-builder, and
//         locally to verify the bundle. Resolves output paths relative to this
//         script, so cwd does not matter.

const fs = require('fs');
const path = require('path');
const http = require('http');
const https = require('https');
const zlib = require('zlib');
const crypto = require('crypto');
const { fileURLToPath } = require('url');

const LOWA_CDN = 'https://cdn.zetaoffice.net/zetaoffice_latest/';

// Where the LOWA runtime files come from. Default = the ZetaOffice CDN (so an
// unset env keeps the build byte-identical). LOWA_BASE_URL self-hosts a custom
// build — an https/http URL (e.g. Aliyun OSS) or a file:// directory. We force a
// trailing slash so `base + 'soffice.js'` always joins correctly.
const LOWA_BASE = engineBaseFor(withTrailingSlash(process.env.LOWA_BASE_URL || LOWA_CDN), process.platform);
const usingCustomBase = LOWA_BASE !== LOWA_CDN;
// LOWA_FONT_BASE (optional): a copy of the pinned fonts, stored under their dist names (cjk-kai.ttf, …, the
// Fangsong ttf already extracted). Tried first for every pinned font; a miss, stall or sha mismatch falls back to
// the upstream URL. The demo build points it at Beijing OSS, because GitHub and jsDelivr stall from mainland China
// (dev-board#1940). Unset = upstream only, byte-identical to before.
const FONT_BASE = process.env.LOWA_FONT_BASE ? withTrailingSlash(process.env.LOWA_FONT_BASE) : null;

// LOWA_ENGINE_COPY (optional, set by our automated checks): a copy of the engine files that is quicker to reach
// from GitHub's runners than LOWA_BASE_URL (dev-board#2971). It is a prefix: the engine version (last path segment
// of LOWA_BASE_URL) and '/<file>' are appended, which gives the assets of the release lowa-engine-<version>. Each
// file gets one attempt and must match demo/lowa-engine.sha256.json; otherwise it comes from LOWA_BASE_URL.
// Unset = LOWA_BASE_URL only. Builds that go to users leave it unset.
const ENGINE_COPY = process.env.LOWA_ENGINE_COPY || null;
const ENGINE_VERSION = LOWA_BASE.split('/').slice(-2)[0];
const ENGINE_PINS = ENGINE_COPY ? require('../../demo/lowa-engine.sha256.json') : {};

function withTrailingSlash(s) { return s.endsWith('/') ? s : s + '/'; }

// Windows (AWD and KW) keeps the 1 GB engine r11 when the pin is the 2 GB r12
// (dev-board#1939 A1, lead decision 2026-12-10). V8 on Windows commits the whole
// fixed shared wasm memory per renderer up front: ~1,050 MB at 1 GB vs ~2,080 MB
// at 2 GB (3 renderers: +3.2 GB vs +6.2 GB system commit; working set the same).
// mac/linux commit lazily, so they take r12. Evidence: CI run 48458405389
// (branch e/a1-wincommit), notes in ops readiness/qa/a1-heap/wincommit-probe-run48458405389.txt.
// Desktop builds run natively per OS, so the build platform is the target.
// From r14 every engine build also ships a 1 GB relink of the same tree ("-1g"),
// so Windows gets the same fixes (dev-board#2210).
function engineBaseFor(base, platform) {
  if (platform !== 'win32') return base;
  return base.replace(/-zh-r12\/$/, '-zh-r11/').replace(/-zh-r(1[4-9]|[2-9]\d)\/$/, '-zh-r$1-1g/');
}

// Content-encodings we know how to decode (for the magic check) AND replay (via
// the sidecar). Anything else trips the build rather than shipping bytes the
// server can't serve correctly. null = identity (raw bytes).
const ALLOWED_ENCODINGS = new Set([null, 'br', 'gzip']);
// CJK fonts (all OFL-1.1), pinned versions. 宋体/黑体/微软雅黑/仿宋/楷体 are
// proprietary and CANNOT ship; instead we bundle one open font per Chinese
// typeface CATEGORY and zetaOfficeBoot.js's fontconfig aliases map the
// proprietary names onto them (黑体类→Noto Sans SC, 宋体类→Noto Serif SC,
// 楷体类→LXGW WenKai, 仿宋类→Zhuque Fangsong). SubsetOTF/SC = the
// Simplified-Chinese subset rather than the all-CJK OTF.
const FONT_SANS_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-cjk@Sans2.004/Sans/SubsetOTF/SC/NotoSansSC-Regular.otf';
const FONT_SERIF_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-cjk@Serif2.002/Serif/SubsetOTF/SC/NotoSerifSC-Regular.otf';
const FONT_KAI_URL = 'https://github.com/lxgw/LxgwWenKai/releases/download/v1.520/LXGWWenKai-Regular.ttf';
// Zhuque only publishes a zip; zipEntry extracts the single ttf inside.
const FONT_FANGSONG_URL = 'https://github.com/TrionesType/zhuque/releases/download/v0.212/ZhuqueFangsong-v0.212.zip';
// Multilingual fonts (OFL-1.1): SubsetOTF/SC lacks Hangul (0/11,172) and LOWA's
// bundled Liberation/Carlito/Caladea contain 0 Thai/SEA/CTL glyphs. Bundling
// Korean Sans/Serif + Thai Sans/Serif + SEA/CTL Noto fonts ensures Korean, Thai,
// Khmer, Lao, Myanmar, Arabic, and Devanagari render natively without tofu (□).
// Names keep the `cjk-` prefix so build-patch-assets.js (`/^cjk[.-]/`) excludes
// all font binaries from lightweight wrapper patches.
const FONT_KR_SANS_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-cjk@Sans2.004/Sans/SubsetOTF/KR/NotoSansKR-Regular.otf';
const FONT_KR_SERIF_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-cjk@Serif2.002/Serif/SubsetOTF/KR/NotoSerifKR-Regular.otf';
const FONT_THAI_SANS_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-fonts@main/hinted/ttf/NotoSansThai/NotoSansThai-Regular.ttf';
const FONT_THAI_SERIF_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-fonts@main/hinted/ttf/NotoSerifThai/NotoSerifThai-Regular.ttf';
// The legacy jsDelivr/googlefonts route returns 403; pin the canonical upstream revision.
const FONT_KHMER_URL = 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansKhmer/NotoSansKhmer-Regular.ttf';
const FONT_LAO_URL = 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansLao/NotoSansLao-Regular.ttf';
const FONT_MYANMAR_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-fonts@main/hinted/ttf/NotoSansMyanmar/NotoSansMyanmar-Regular.ttf';
const FONT_ARABIC_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-fonts@main/hinted/ttf/NotoSansArabic/NotoSansArabic-Regular.ttf';
const FONT_DEVANAGARI_URL = 'https://cdn.jsdelivr.net/gh/googlefonts/noto-fonts@main/hinted/ttf/NotoSansDevanagari/NotoSansDevanagari-Regular.ttf';

// Integrity pins for every baked font (sha256 of the file as stored in dist) plus,
// where the primary is jsDelivr, a mirror of the SAME pinned file on
// raw.githubusercontent.com. jsDelivr intermittently answers 403/5xx, which used
// to fail unrelated desktop builds; on such a failure we fall back to the mirror.
// Khmer/Lao are the other way round: primary raw.githubusercontent.com, which stalls
// from mainland China (dev-board#1940: no data in 25 s), mirror = the same pinned
// commit on jsDelivr's gh route (answers in ~1 s there; sha256 identical).
// The sha256 is verified whatever the source, so a mirror (or a moved `@main`)
// can never silently change the shipped bytes.
const FONT_PINS = {
  'cjk.ttc':             { sha256: 'faa6c9df652116dde789d351359f3d7e5d2285a2b2a1f04a2d7244df706d5ea9',
                           mirror: 'https://raw.githubusercontent.com/googlefonts/noto-cjk/Sans2.004/Sans/SubsetOTF/SC/NotoSansSC-Regular.otf' },
  'cjk-serif.otf':       { sha256: 'b634f451523f7e1cdacf4afd2143cf5913dbab8979f753921de759e0243989bd',
                           mirror: 'https://raw.githubusercontent.com/googlefonts/noto-cjk/Serif2.002/Serif/SubsetOTF/SC/NotoSerifSC-Regular.otf' },
  'cjk-kai.ttf':         { sha256: '8d6ba638ac9553413354cfaab97637c1cd778444e259441ea1e5f8fb2c697fba' },
  'cjk-fangsong.ttf':    { sha256: '558c62730844fe54ba220146ed62f859d4e2880188d92d985f8921c6e3743bc4' },
  'cjk-kr.otf':          { sha256: '69975a0ac8472717870aefeab0a4d52739308d90856b9955313b2ad5e0148d68',
                           mirror: 'https://raw.githubusercontent.com/googlefonts/noto-cjk/Sans2.004/Sans/SubsetOTF/KR/NotoSansKR-Regular.otf' },
  'cjk-kr-serif.otf':    { sha256: '03b36b1927525d93f35227a8816c8bf82d751b89ac4122b40f74949004ccfa69',
                           mirror: 'https://raw.githubusercontent.com/googlefonts/noto-cjk/Serif2.002/Serif/SubsetOTF/KR/NotoSerifKR-Regular.otf' },
  'cjk-thai.ttf':        { sha256: '404ddfb5ed0aaa6b6ec8a85700d682978992062d67da93903967b56cbd9a4acc',
                           mirror: 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansThai/NotoSansThai-Regular.ttf' },
  'cjk-thai-serif.ttf':  { sha256: '36718303c18459aa1a6010c71566b1487b4385e923cb13e367ff7e7fba218ae0',
                           mirror: 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSerifThai/NotoSerifThai-Regular.ttf' },
  'cjk-khmer.ttf':       { sha256: '5c1ec068352f1e1fe8e7a3218230360d054e104d377ef40c0423b17c34c3c259',
                           mirror: 'https://cdn.jsdelivr.net/gh/notofonts/noto-fonts@ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansKhmer/NotoSansKhmer-Regular.ttf' },
  'cjk-lao.ttf':         { sha256: '4a64d40850990992913d4be44b2e87a93d52f76882c1f0c0755edcb12ec57aa2',
                           mirror: 'https://cdn.jsdelivr.net/gh/notofonts/noto-fonts@ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansLao/NotoSansLao-Regular.ttf' },
  'cjk-myanmar.ttf':     { sha256: '9dd2bc76a822a974efce803a4b07302d14d01d5c1fa9e33a258d15a9cb513a7d',
                           mirror: 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansMyanmar/NotoSansMyanmar-Regular.ttf' },
  'cjk-arabic.ttf':      { sha256: 'ceea25b464a656dc3b26849bab9356740401af62aedf1bfa8b7f0d9b75925b1b',
                           mirror: 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansArabic/NotoSansArabic-Regular.ttf' },
  'cjk-devanagari.ttf':  { sha256: '385e78e6359a9d88a0f243d53b1209d7548361ba2194e2b9ec779bcaa7e8949d',
                           mirror: 'https://raw.githubusercontent.com/notofonts/noto-fonts/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf/NotoSansDevanagari/NotoSansDevanagari-Regular.ttf' },
};

const distRoot = path.join(__dirname, '../../frontend/dist/zetaoffice');

// Metric-adjusted faces of the Chinese fonts (dev-board#2231, cjk-metric-fonts.js), derived from the pinned
// files above after they validate. The editor loads the collections (source face + metric faces sharing the
// glyph tables) instead of cjk.ttc / cjk-serif.otf, which stay for the backend. The output is pinned too: the
// derivation is deterministic, and a change in it must be reviewed. The OFL text and the modification note ship
// next to them.
const { buildCollection, METRIC_COLLECTIONS } = require('./cjk-metric-fonts');
const METRIC_FONT_PINS = {
  'cjk-sans-faces.ttc':  'a6365cb49407afb57ecb0fc5cd2e011fdcf13209745f5e221702b31595a7141c',
  'cjk-serif-faces.ttc': '79f3b6d9bf7887b646c36845e718cf3c7471a229b023ee236882a17a89df1d71',
};
const METRIC_FONT_TEXTS = {
  'cjk-metric-fonts-OFL.txt': path.join(__dirname, 'fonts/OFL-1.1-noto-cjk.txt'),
  'cjk-metric-fonts-NOTICE.txt': path.join(__dirname, 'fonts/cjk-metric-fonts-NOTICE.txt'),
};
function sha256(bytes) { return crypto.createHash('sha256').update(bytes).digest('hex'); }
function deriveMetricFonts(root = distRoot) {
  for (const c of METRIC_COLLECTIONS) {
    const destPath = path.join(root, c.dest);
    if (fs.existsSync(destPath) && sha256(fs.readFileSync(destPath)) === METRIC_FONT_PINS[c.dest]) {
      console.log('  = ' + c.dest + ' (cached)');
      continue;
    }
    const out = buildCollection(fs.readFileSync(path.join(root, c.src)), c.faces);
    const got = sha256(out);
    if (got !== METRIC_FONT_PINS[c.dest]) throw new Error('validation failed for ' + c.dest + ': sha256 ' + got + ' != pinned ' + METRIC_FONT_PINS[c.dest]);
    fs.writeFileSync(destPath + '.part', out);
    fs.renameSync(destPath + '.part', destPath);
    console.log('  + ' + c.dest + ' (' + c.src + ' + ' + c.faces.map((f) => f.family).join(', ') + ')');
  }
  for (const [name, from] of Object.entries(METRIC_FONT_TEXTS)) fs.copyFileSync(from, path.join(root, name));
}

// Every font file the editor asks for (url and fallbackUrl in frontend/src/zetaoffice/bundled-fonts.js) must be in
// the bundle. dev-board#2231: 0.94.2 shipped an editor that requests cjk-sans-faces.ttc / cjk-serif-faces.ttc with
// installers built by a fetch script that never made them (two 404s per boot, the fix silently absent).
const BUNDLED_FONTS_SRC = path.join(__dirname, '../../frontend/src/zetaoffice/bundled-fonts.js');
function editorFontFiles(src = BUNDLED_FONTS_SRC) {
  const text = fs.readFileSync(src, 'utf8');
  const files = new Set();
  for (const m of text.matchAll(/\b(?:url|fallbackUrl):\s*'\.\/([^'/]+)'/g)) files.add(m[1]);
  if (!files.size) throw new Error('no font urls found in ' + src + ' (format changed? update editorFontFiles)');
  return [...files].sort();
}
function assertEditorFontsPresent(root = distRoot, src = BUNDLED_FONTS_SRC) {
  const missing = editorFontFiles(src).filter((f) => !fs.existsSync(path.join(root, f)));
  if (missing.length) {
    throw new Error('the editor requests font files the bundle lacks: ' + missing.join(', ') + ' (in ' + root +
      '; add them to ASSETS / METRIC_COLLECTIONS or drop them from bundled-fonts.js)');
  }
}

// serve: 'lowa'   -> served by /lowa/*; stored as received; encoding replayed.
//        'static' -> served by the plain static handler (no encoding replay), so
//                    it MUST be identity on disk (we request identity + assert).
// encoding: the content-encoding EXPECTED from the DEFAULT CDN; asserted only on
//           the default path so a CDN change still trips the build. With a custom
//           LOWA_BASE_URL the expected encoding is unknown, so we accept whatever
//           the source actually sends (any ALLOWED_ENCODINGS) and record that.
// magic: shape check applied to the DECOMPRESSED content.
const ASSETS = [
  { url: LOWA_BASE + 'soffice.js',               dest: 'lowa/soffice.js',               serve: 'lowa',   encoding: null, magic: 'js', transform: 'stripEmbindLeakWarning' },
  { url: LOWA_BASE + 'soffice.wasm',             dest: 'lowa/soffice.wasm',             serve: 'lowa',   encoding: 'br', magic: 'wasm' },
  { url: LOWA_BASE + 'soffice.data',             dest: 'lowa/soffice.data',             serve: 'lowa',   encoding: 'br', magic: 'blob' },
  { url: LOWA_BASE + 'soffice.data.js.metadata', dest: 'lowa/soffice.data.js.metadata', serve: 'lowa',   encoding: null, magic: 'json' },
  { url: FONT_SANS_URL,                          dest: 'cjk.ttc',                       serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_SERIF_URL,                         dest: 'cjk-serif.otf',                 serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_KAI_URL,                           dest: 'cjk-kai.ttf',                   serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_FANGSONG_URL,                      dest: 'cjk-fangsong.ttf',              serve: 'static', encoding: null, magic: 'font',
    zipEntry: 'ZhuqueFangsong-Regular.ttf' },
  { url: FONT_KR_SANS_URL,                       dest: 'cjk-kr.otf',                    serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_KR_SERIF_URL,                      dest: 'cjk-kr-serif.otf',              serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_THAI_SANS_URL,                     dest: 'cjk-thai.ttf',                  serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_THAI_SERIF_URL,                    dest: 'cjk-thai-serif.ttf',            serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_KHMER_URL,                         dest: 'cjk-khmer.ttf',                 serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_LAO_URL,                           dest: 'cjk-lao.ttf',                   serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_MYANMAR_URL,                       dest: 'cjk-myanmar.ttf',               serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_ARABIC_URL,                        dest: 'cjk-arabic.ttf',                serve: 'static', encoding: null, magic: 'font' },
  { url: FONT_DEVANAGARI_URL,                    dest: 'cjk-devanagari.ttf',            serve: 'static', encoding: null, magic: 'font' },
];

// Minimal single-entry zip extraction (Zhuque ships a zip with one ttf inside;
// no unzip dependency in the build scripts). Parses the End-of-Central-Directory
// record, walks the central directory to the named entry, and inflates it.
function unzipEntry(buf, entryName) {
  let eocd = -1;
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 22 - 65536); i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  }
  if (eocd < 0) throw new Error('zip: EOCD not found');
  const count = buf.readUInt16LE(eocd + 10);
  let off = buf.readUInt32LE(eocd + 16);
  for (let i = 0; i < count; i++) {
    if (buf.readUInt32LE(off) !== 0x02014b50) throw new Error('zip: bad central directory entry');
    const method = buf.readUInt16LE(off + 10);
    const compSize = buf.readUInt32LE(off + 20);
    const nameLen = buf.readUInt16LE(off + 28);
    const extraLen = buf.readUInt16LE(off + 30);
    const commentLen = buf.readUInt16LE(off + 32);
    const localOff = buf.readUInt32LE(off + 42);
    const name = buf.toString('utf8', off + 46, off + 46 + nameLen);
    if (name === entryName) {
      const lNameLen = buf.readUInt16LE(localOff + 26);
      const lExtraLen = buf.readUInt16LE(localOff + 28);
      const dataStart = localOff + 30 + lNameLen + lExtraLen;
      const data = buf.subarray(dataStart, dataStart + compSize);
      if (method === 0) return Buffer.from(data);
      if (method === 8) return zlib.inflateRawSync(data);
      throw new Error('zip: unsupported compression method ' + method);
    }
    off += 46 + nameLen + extraLen + commentLen;
  }
  throw new Error('zip: entry not found: ' + entryName);
}

// Fetch a URL (http(s) or file://); resolves {encoding, body:Buffer}. A folder has
// no content-encoding: a self-built engine lies there raw, a plain copy of a
// server that sends brotli is still brotli (it decompresses to something larger).
function fetchUrl(url, headers) {
  if (url.startsWith('file://')) {
    const body = fs.readFileSync(fileURLToPath(url));
    return Promise.resolve({ encoding: storedEncoding(url, body), body });
  }
  return get(url, headers);
}
function storedEncoding(name, body) {
  if (/\.(wasm|data)$/.test(name)) {
    try { if (zlib.brotliDecompressSync(body).length > body.length) return 'br'; } catch (e) { /* raw */ }
  }
  return null;
}

// Transient CDN failures (mid-handshake TLS disconnects, 5xx) can strike several
// times in a row during a release; retry each download with backoff before
// failing the build. Deterministic failures (encoding mismatch, magic check on a
// complete body) happen after this layer and are NOT retried; neither is a file
// the server says it does not have (404/410).
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function fetchUrlWithRetry(url, headers, attempts = 3) {
  for (let i = 1; ; i++) {
    try { return await fetchUrl(url, headers); }
    catch (e) {
      if (i >= attempts || e.status === 404 || e.status === 410) throw e;
      const delay = 2000 * i;
      console.warn('\n  ! ' + url + ' failed (attempt ' + i + '/' + attempts + '): ' +
        (e.message || e) + '; retrying in ' + (delay / 1000) + 's');
      await sleep(delay);
    }
  }
}

// Font download: primary first (one attempt when a mirror exists, so a 403 falls
// through immediately), then the pinned mirror. FONT_URL_REWRITE="from=to" rewrites
// a prefix of the PRIMARY url only (test hook: point it at a local server that
// answers 403 to exercise the fallback).
async function fetchAssetBody(a, headers) {
  const pin = FONT_PINS[a.dest];
  if (!pin || !pin.mirror) return fetchUrlWithRetry(a.url, headers);
  const [from, to] = (process.env.FONT_URL_REWRITE || '=').split('=');
  const primary = from && a.url.startsWith(from) ? to + a.url.slice(from.length) : a.url;
  try { return await fetchUrlWithRetry(primary, headers, 1); }
  catch (e) {
    console.warn('\n  ! ' + a.dest + ': ' + (e.message || e) + '; falling back to ' + pin.mirror);
    return fetchUrlWithRetry(pin.mirror, headers);
  }
}

// One attempt at LOWA_FONT_BASE + dest; null (fall back to upstream) unless the bytes match the pin.
async function fetchFontCopy(a) {
  if (!FONT_BASE || !FONT_PINS[a.dest]) return null;
  try {
    const { encoding, body } = await fetchUrlWithRetry(FONT_BASE + a.dest, { 'Accept-Encoding': 'identity' }, 1);
    if (encoding) throw new Error('font copy must be identity, got ' + encoding);
    checkSha(body, a);
    return body;
  } catch (e) {
    console.warn('\n  ! ' + a.dest + ' from font base: ' + (e.message || e) + '; using ' + a.url);
    return null;
  }
}

// One attempt at the engine copy; null (fall back to LOWA_BASE_URL) unless the file, as stored, matches the
// repository's sha256 list. A release sends no content-encoding, so brotli is recognised from the bytes.
async function fetchEngineCopy(a) {
  if (!ENGINE_COPY || a.serve !== 'lowa') return null;
  const file = path.basename(a.dest);
  try {
    const pin = (ENGINE_PINS['lowa-engine/' + ENGINE_VERSION] || {})[file];
    if (!pin) throw new Error('demo/lowa-engine.sha256.json does not list ' + ENGINE_VERSION);
    const { encoding, body } = await fetchUrlWithRetry(ENGINE_COPY + ENGINE_VERSION + '/' + file, {}, 1);
    const out = applyTransform(a, body, encoding || storedEncoding(file, body));
    const got = sha256(out.bytes);
    if (got !== pin) throw new Error('sha256 ' + got + ' != pinned ' + pin);
    return out;
  } catch (e) {
    console.warn('\n  ! ' + a.dest + ' from engine copy: ' + (e.message || e) + '; using ' + a.url);
    return null;
  }
}

function checkSha(bytes, a) {
  const pin = FONT_PINS[a.dest];
  if (!pin) return;
  const got = crypto.createHash('sha256').update(bytes).digest('hex');
  if (got !== pin.sha256) throw new Error('validation failed for ' + a.dest + ': sha256 ' + got + ' != pinned ' + pin.sha256);
}

// A connection that goes silent mid-body never errors on its own: CI once sat 20 min
// in this step until the job was cancelled, and the retry below never got a turn.
// No bytes for IDLE_MS -> fail this attempt (a slow but flowing download is fine).
const IDLE_MS = Number(process.env.LOWA_FETCH_IDLE_MS) || 60000;

// GET with up to 5 redirects; resolves {encoding, body:Buffer}.
function get(url, headers, redirects = 0) {
  const mod = url.startsWith('http://') ? http : https;
  return new Promise((resolve, reject) => {
    const req = mod.request(url, { method: 'GET', headers }, (res) => {
      res.on('aborted', () => reject(new Error('GET ' + url + ' -> connection aborted mid-body')));
      const sc = res.statusCode || 0;
      if (sc >= 300 && sc < 400 && res.headers.location && redirects < 5) {
        res.resume();
        return resolve(get(new URL(res.headers.location, url).toString(), headers, redirects + 1));
      }
      if (sc !== 200) { res.resume(); return reject(Object.assign(new Error('GET ' + url + ' -> HTTP ' + sc), { status: sc })); }
      // 只在 end 时 Buffer.concat 从不校验实收字节数是否等于服务器声明的
      // Content-Length——连接中途断开时 Node 照样触发 'end'，截断的响应体会被
      // 当成完整文件收下。声明了 Content-Length 就必须对上。
      const expectedLength = res.headers['content-length'] != null ? Number(res.headers['content-length']) : null;
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const body = Buffer.concat(chunks);
        if (expectedLength != null && !Number.isNaN(expectedLength) && body.length !== expectedLength) {
          return reject(new Error('GET ' + url + ' -> truncated response: Content-Length ' +
            expectedLength + ' but received ' + body.length + ' bytes'));
        }
        resolve({ encoding: res.headers['content-encoding'] || null, body });
      });
      res.on('error', reject);
    });
    req.setTimeout(IDLE_MS, () => {
      reject(new Error('GET ' + url + ' -> stalled: no data for ' + (IDLE_MS % 1000 ? IDLE_MS + ' ms' : IDLE_MS / 1000 + ' s')));
      req.destroy();
    });
    req.on('error', reject);
    req.end();
  });
}

// Decompress (if br/gzip) then check magic bytes / shape. Catches truncation and
// HTML error bodies; corrupt brotli throws on decompress.
function decode(body, encoding) {
  if (encoding === 'br') return zlib.brotliDecompressSync(body);
  if (encoding === 'gzip') return zlib.gunzipSync(body);
  return body;
}

function checkMagic(raw, magic, dest) {
  const fail = (why) => { throw new Error('validation failed for ' + dest + ': ' + why); };
  if (raw.length < 16) fail('too small (' + raw.length + ' bytes)');
  const tag = raw.toString('latin1', 0, 4);
  if (raw[0] === 0x3c) fail('looks like HTML (starts with "<")');
  switch (magic) {
    case 'wasm':
      // 同 'js'/'blob' 一样加最小体积下限：不然截断下载只要保留正确的开头 4
      // 字节就会被当成完整文件收下（且 cachedOk 复验用的是同一套规则，一坏永坏）。
      if (raw.length < 1024) fail('suspiciously small WASM (' + raw.length + ' bytes)');
      if (!(raw[0] === 0x00 && raw[1] === 0x61 && raw[2] === 0x73 && raw[3] === 0x6d)) fail('not a WASM module (\\0asm)');
      break;
    case 'font':
      if (raw.length < 1024) fail('suspiciously small font (' + raw.length + ' bytes)');
      if (tag !== 'OTTO' && tag !== 'ttcf' && tag !== 'true' &&
          !(raw[0] === 0x00 && raw[1] === 0x01 && raw[2] === 0x00 && raw[3] === 0x00)) fail('not a TTF/OTF/TTC font');
      break;
    case 'json':
      if (raw.toString('utf8', 0, 64).trim()[0] !== '{') fail('not JSON');
      break;
    case 'js':
      if (raw.length < 1024) fail('suspiciously small JS (' + raw.length + ' bytes)');
      break;
    case 'blob':
      if (raw.length < 1024) fail('suspiciously small blob (' + raw.length + ' bytes)');
      break;
  }
}

// Encoding each baked file was stored with, from the sidecar a previous run
// wrote (basename -> encoding). Authoritative for idempotent re-runs on the
// default CDN: a brotli blob must be decoded as br to validate, and 'blob'/'js'
// magic is too lenient to infer that from the bytes alone. Missing/stale -> the
// file just re-downloads.
function loadExistingEncodings() {
  try { return JSON.parse(fs.readFileSync(path.join(distRoot, 'lowa/.encodings.json'), 'utf8')); }
  catch (e) { return {}; }
}
const existingEncodings = loadExistingEncodings();

// Text transforms for JS glue (see lowa-js-patches.js). Applied to identity bytes
// only; an encoded soffice.js (custom LOWA_BASE_URL) is decoded and stored identity.
const { stripEmbindLeakWarning } = require('./lowa-js-patches');
const TRANSFORMS = { stripEmbindLeakWarning };
function applyTransform(a, bytes, enc) {
  if (!a.transform) return { bytes, enc };
  const text = decode(bytes, enc).toString('utf8');
  const { text: out, changed } = TRANSFORMS[a.transform](text);
  console.log('  ~ ' + a.dest + ': ' + a.transform + (changed ? ' applied' : ' not needed (anchor absent)'));
  return { bytes: changed ? Buffer.from(out, 'utf8') : bytes, enc: changed ? null : enc };
}

// Which base the on-disk runtime came from (lowa/.source.json, written after a
// complete fetch; the address as its sha256, so that no build result names it). A custom LOWA_BASE_URL used to force a re-download on every run
// in case the files on disk were a different engine; but CI always sets it, so its
// restored actions/cache never covered the 42 MB runtime (8-16 min per real-engine
// job, dev-board#2128). Published engine paths are versioned and never overwritten
// (deploy/publish-lowa-engine.sh), so files stamped with the SAME http(s) base are
// that engine. A file:// base is a local build being iterated on: always re-read.
const SOURCE_STAMP = 'lowa/.source.json';
function runtimeReusable(stamp, base) {
  return !!stamp && stamp.base === sha256(base) && /^https?:\/\//.test(base);
}
function loadSourceStamp() {
  try { return JSON.parse(fs.readFileSync(path.join(distRoot, SOURCE_STAMP), 'utf8')); }
  catch (e) { return null; }
}
const reuseCustomRuntime = usingCustomBase && runtimeReusable(loadSourceStamp(), LOWA_BASE);

// If an on-disk file already decodes + validates, return {enc} (the encoding it
// was stored with, for re-recording); else null (re-download).
function cachedOk(destPath, a) {
  const enc = existingEncodings[path.basename(a.dest)] || null;
  try {
    const raw = fs.readFileSync(destPath);
    checkMagic(decode(raw, enc), a.magic, destPath);
    checkSha(raw, a);
    return { enc };
  } catch (e) { return null; }
}

// Returns { size, enc } — enc is the content-encoding the bytes are stored with
// (null = identity), used to build the sidecar.
async function fetchAsset(a) {
  const destPath = path.join(distRoot, a.dest);
  // A custom LOWA_BASE_URL reuses the runtime on disk only when it is stamped with
  // that same versioned base (see runtimeReusable). Fonts are independent of
  // LOWA_BASE_URL and sha256-pinned, so they may be reused on either path.
  if ((!usingCustomBase || reuseCustomRuntime || FONT_PINS[a.dest]) && fs.existsSync(destPath)) {
    const hit = cachedOk(destPath, a);
    if (hit) {
      if (a.transform) {
        const t = applyTransform(a, fs.readFileSync(destPath), hit.enc);
        if (t.enc !== hit.enc || t.bytes.length !== fs.statSync(destPath).size) {
          fs.writeFileSync(destPath + '.part', t.bytes);
          fs.renameSync(destPath + '.part', destPath);
          hit.enc = t.enc;
        }
      }
      const mb = (fs.statSync(destPath).size / 1048576).toFixed(1);
      console.log('  = ' + a.dest + ' (cached, ' + mb + ' MB on disk)');
      return { size: fs.statSync(destPath).size, enc: hit.enc };
    }
  }
  process.stdout.write('  ↓ ' + a.dest + ' …');
  const font = await fetchFontCopy(a);
  const copy = font ? { bytes: font, enc: null } : await fetchEngineCopy(a);
  if (copy) {
    checkMagic(decode(copy.bytes, copy.enc), a.magic, a.dest);
    fs.mkdirSync(path.dirname(destPath), { recursive: true });
    fs.writeFileSync(destPath + '.part', copy.bytes);
    fs.renameSync(destPath + '.part', destPath);
    console.log(' ' + (copy.bytes.length / 1048576).toFixed(1) + ' MB (' + (font ? 'font base' : 'engine copy') + ')');
    return { size: copy.bytes.length, enc: copy.enc };
  }
  // 'static' assets are served without encoding replay, so insist on identity.
  const reqHeaders = a.serve === 'static' ? { 'Accept-Encoding': 'identity' } : {};
  const { encoding, body } = await fetchAssetBody(a, reqHeaders);
  const enc = encoding || null;
  // Default CDN: assert the encoding we expect, so a CDN change trips the build.
  // Custom LOWA_BASE_URL: the encoding is unknown, so accept whatever the source
  // sends as long as we can decode + replay it (checked next).
  if (!usingCustomBase && enc !== a.encoding) {
    throw new Error(a.dest + ': expected content-encoding ' + JSON.stringify(a.encoding) +
      ' but CDN sent ' + JSON.stringify(enc) + ' (serving would corrupt; aborting)');
  }
  if (!ALLOWED_ENCODINGS.has(enc)) {
    throw new Error(a.dest + ': content-encoding ' + JSON.stringify(enc) +
      ' is not supported (expected identity, br, or gzip)');
  }
  // 'static' files are served without encoding replay, so they must be identity.
  if (a.serve === 'static' && enc !== null) {
    throw new Error(a.dest + ': static asset must be identity but source sent ' + JSON.stringify(enc));
  }
  // Zip-packaged asset: store the extracted entry, not the archive.
  let out = body;
  let storedEnc = a.zipEntry ? null : enc;
  if (a.zipEntry) out = unzipEntry(decode(body, enc), a.zipEntry);
  if (a.transform) ({ bytes: out, enc: storedEnc } = applyTransform(a, out, storedEnc));
  checkMagic(decode(out, storedEnc), a.magic, a.dest);
  checkSha(out, a);
  fs.mkdirSync(path.dirname(destPath), { recursive: true });
  fs.writeFileSync(destPath + '.part', out);
  fs.renameSync(destPath + '.part', destPath);
  console.log(' ' + (out.length / 1048576).toFixed(1) + ' MB' + (storedEnc ? ' (' + storedEnc + ')' : ''));
  return { size: out.length, enc: storedEnc };
}

async function main() {
  // --fonts-only: just the pinned fonts and their metric copies (a local `npm run build:zetaoffice` empties dist;
  // without the CJK fonts Chinese text is laid out with an arbitrary fallback and page counts are wrong).
  if (process.argv.includes('--fonts-only')) {
    console.log('Fetching the bundled fonts into ' + distRoot);
    for (const a of ASSETS) if (FONT_PINS[a.dest]) await fetchAsset(a);
    deriveMetricFonts();
    assertEditorFontsPresent();
    return;
  }
  console.log('Fetching LOWA runtime + CJK font into ' + distRoot);
  if (usingCustomBase) console.log('  LOWA source: ' + LOWA_BASE + ' (LOWA_BASE_URL)');
  // 未设 LOWA_BASE_URL 时拿的是上游通用 zetaoffice_latest，不是发版用的自建 zh-CN 引擎
  // （desktop-build.yml / model-matrix.yml 固定 24.2.8-zh-r17；Windows 取 r17-1g）。本地测性能或对拍时会量错引擎（office-tier1 O8 实踩）。
  else console.warn('  ⚠ LOWA_BASE_URL is unset: fetching the generic upstream engine (' + LOWA_CDN + '), NOT the production build.\n' +
    '    For production parity set LOWA_BASE_URL to the address in .github/workflows/desktop-build.yml.');

  // Build the sidecar from the encoding ACTUALLY stored per file, so a
  // self-hosted identity engine records nothing (served raw) while the CDN's
  // brotli files record 'br'. zetaoffice-server.js replays these on serve;
  // without it the browser would get brotli bytes as raw wasm and fail to boot.
  // Not reusing: drop any old stamp before the first byte lands, so a fetch that
  // dies half way never leaves mixed files labelled as the previous engine.
  if (usingCustomBase && !reuseCustomRuntime) fs.rmSync(path.join(distRoot, SOURCE_STAMP), { force: true });
  else if (reuseCustomRuntime) console.log('  runtime on disk is stamped ' + LOWA_BASE + ': reusing what validates');
  let total = 0;
  const encodings = {};
  for (const a of ASSETS) {
    const { size, enc } = await fetchAsset(a);
    total += size;
    if (a.serve === 'lowa' && enc) encodings[path.basename(a.dest)] = enc;
  }
  deriveMetricFonts();
  assertEditorFontsPresent();
  fs.writeFileSync(path.join(distRoot, 'lowa/.encodings.json'), JSON.stringify(encodings) + '\n');
  // Written last: only a complete, validated runtime is ever stamped reusable.
  fs.writeFileSync(path.join(distRoot, SOURCE_STAMP), JSON.stringify({ base: sha256(LOWA_BASE) }) + '\n');

  console.log('LOWA + font baked: ' + (total / 1048576).toFixed(1) + ' MB total under ' + distRoot);
  console.log('  encodings: ' + JSON.stringify(encodings));
}

// require.main 判断：直接执行（node fetch-lowa-assets.js / npm 脚本）时行为不变，
// 照旧跑 main() 真下载；被测试文件 require() 拿 checkMagic 时不触发下载副作用。
if (require.main === module) {
  main().catch((e) => { console.error('fetch-lowa-assets failed:', e.message || e); process.exit(1); });
}

module.exports = { checkMagic, runtimeReusable, get, fetchUrl, fetchUrlWithRetry, fetchFontCopy, fetchEngineCopy, FONT_PINS, ENGINE_PINS, METRIC_FONT_PINS, deriveMetricFonts, editorFontFiles, assertEditorFontsPresent, engineBaseFor };
