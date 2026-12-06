// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

(function (root, factory) {
  var api = factory();
  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (root) {
    root.AwdBibParser = api;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';

  var MONTH_MAP = {
    jan: 1, january: 1, '1': 1, '01': 1,
    feb: 2, february: 2, '2': 2, '02': 2,
    mar: 3, march: 3, '3': 3, '03': 3,
    apr: 4, april: 4, '4': 4, '04': 4,
    may: 5, '5': 5, '05': 5,
    jun: 6, june: 6, '6': 6, '06': 6,
    jul: 7, july: 7, '7': 7, '07': 7,
    aug: 8, august: 8, '8': 8, '08': 8,
    sep: 9, sept: 9, september: 9, '9': 9, '09': 9,
    oct: 10, october: 10, '10': 10,
    nov: 11, november: 11, '11': 11,
    dec: 12, december: 12, '12': 12
  };

  var ACCENT_MAP = {
    '"': { a: '\u00e4', e: '\u00eb', i: '\u00ef', o: '\u00f6', u: '\u00fc', y: '\u00ff', A: '\u00c4', E: '\u00cb', I: '\u00cf', O: '\u00d6', U: '\u00dc', Y: '\u0178' },
    "'": { a: '\u00e1', c: '\u0107', e: '\u00e9', i: '\u00ed', l: '\u013a', n: '\u0144', o: '\u00f3', r: '\u0155', s: '\u015b', u: '\u00fa', y: '\u00fd', z: '\u017a', A: '\u00c1', C: '\u0106', E: '\u00c9', I: '\u00cd', N: '\u0143', O: '\u00d3', S: '\u015a', U: '\u00da', Y: '\u00dd', Z: '\u0179' },
    '`': { a: '\u00e0', e: '\u00e8', i: '\u00ec', o: '\u00f2', u: '\u00f9', A: '\u00c0', E: '\u00c8', I: '\u00cc', O: '\u00d2', U: '\u00d9' },
    '^': { a: '\u00e2', c: '\u0109', e: '\u00ea', i: '\u00ee', o: '\u00f4', u: '\u00fb', A: '\u00c2', E: '\u00ca', I: '\u00ce', O: '\u00d4', U: '\u00db' },
    '~': { a: '\u00e3', n: '\u00f1', o: '\u00f5', A: '\u00c3', N: '\u00d1', O: '\u00d5' },
    '=': { a: '\u0101', e: '\u0113', i: '\u012b', o: '\u014d', u: '\u016b', A: '\u0100', E: '\u0112', I: '\u012a', O: '\u014c', U: '\u016a' },
    'c': { c: '\u00e7', C: '\u00c7', s: '\u015f', S: '\u015e', t: '\u0163', T: '\u0162' },
    'v': { c: '\u010d', C: '\u010c', d: '\u010f', e: '\u011b', n: '\u0148', r: '\u0159', s: '\u0161', S: '\u0160', t: '\u0165', z: '\u017e', Z: '\u017d' },
    'H': { o: '\u0151', O: '\u0150', u: '\u0171', U: '\u0170' },
    'u': { a: '\u0103', g: '\u011f', A: '\u0102', G: '\u011e' },
    'r': { a: '\u00e5', A: '\u00c5', u: '\u016f', U: '\u016e' }
  };

  var SPECIAL_MACROS = {
    '\\aa': '\u00e5', '\\AA': '\u00c5',
    '\\ae': '\u00e6', '\\AE': '\u00c6',
    '\\oe': '\u0153', '\\OE': '\u0152',
    '\\o': '\u00f8', '\\O': '\u00d8',
    '\\l': '\u0142', '\\L': '\u0141',
    '\\ss': '\u00df',
    '\\&': '&', '\\%': '%', '\\$': '$', '\\#': '#', '\\_': '_'
  };

  var PARTICLES = {
    'von': true, 'van': true, 'der': true, 'den': true, 'de': true, 'del': true,
    'della': true, 'di': true, 'da': true, 'dos': true, 'das': true, 'do': true,
    'la': true, 'le': true, 'du': true, 'des': true, 'ter': true, 'ten': true,
    'al': true, 'el': true, 'ibn': true, 'bin': true, 'st': true
  };

  var BIBTEX_TYPE_TO_CSL = {
    article: 'article-journal',
    book: 'book',
    booklet: 'pamphlet',
    inbook: 'chapter',
    incollection: 'chapter',
    inproceedings: 'paper-conference',
    conference: 'paper-conference',
    proceedings: 'book',
    manual: 'book',
    mastersthesis: 'thesis',
    phdthesis: 'thesis',
    thesis: 'thesis',
    techreport: 'report',
    report: 'report',
    unpublished: 'manuscript',
    online: 'webpage',
    electronic: 'webpage',
    patent: 'patent',
    legislation: 'legislation',
    statute: 'legislation',
    jurisdiction: 'legal_case',
    legal: 'legal_case',
    case: 'legal_case',
    misc: 'document'
  };

  var ZOTERO_TYPE_TO_CSL = {
    journalArticle: 'article-journal',
    book: 'book',
    bookSection: 'chapter',
    conferencePaper: 'paper-conference',
    thesis: 'thesis',
    report: 'report',
    patent: 'patent',
    webpage: 'webpage',
    case: 'legal_case',
    statute: 'legislation',
    bill: 'legislation',
    document: 'document',
    preprint: 'article',
    manuscript: 'manuscript'
  };

  var LBRACE_SENTINEL = '\uE001';
  var RBRACE_SENTINEL = '\uE002';

  function stripBom(str) {
    if (typeof str !== 'string') return '';
    return str.charCodeAt(0) === 0xfeff ? str.slice(1) : str;
  }

  function stripCslMarkup(str) {
    if (!str) return '';
    return String(str).replace(/<\/?(?:i|b|em|strong|sup|sub|sc|span)\b[^>]*>/gi, '').replace(/\s+/g, ' ').trim();
  }

  function unwrapTexFormatting(s) {
    var cmdRe = /\\(?:emph|textit|textbf|textsc|textrm|texttt|text|url)\s*\{/g;
    var guard = 0;
    while (guard < 20) {
      cmdRe.lastIndex = 0;
      var m = cmdRe.exec(s);
      if (!m) break;
      var openPos = m.index + m[0].length - 1;
      var br = readBracedValue(s, openPos, false);
      if (!br.closed) break;
      s = s.slice(0, m.index) + br.value + s.slice(br.nextPos);
      guard++;
    }
    return s;
  }

  function decodeLatex(raw) {
    if (!raw) return '';
    var s = String(raw);

    // Preserve literal escaped braces before stripping BibTeX case-protection braces
    s = s.replace(/\\\{/g, LBRACE_SENTINEL).replace(/\\\}/g, RBRACE_SENTINEL);

    // Accent macros like {\"u}, \'{e}, \"u, \v{c}, \c{c}, \{\"{\i}\}
    s = s.replace(/\{\\(["'`^~=])\{?\\?([A-Za-z])\}?\}/g, function (m, acc, ch) {
      return (ACCENT_MAP[acc] && ACCENT_MAP[acc][ch]) || m;
    });
    s = s.replace(/\\(["'`^~=])\{?\\?([A-Za-z])\}?/g, function (m, acc, ch) {
      return (ACCENT_MAP[acc] && ACCENT_MAP[acc][ch]) || m;
    });
    s = s.replace(/\{\\([cvHur])\{([A-Za-z])\}\}/g, function (m, acc, ch) {
      return (ACCENT_MAP[acc] && ACCENT_MAP[acc][ch]) || m;
    });
    s = s.replace(/\\([cvHur])\{([A-Za-z])\}/g, function (m, acc, ch) {
      return (ACCENT_MAP[acc] && ACCENT_MAP[acc][ch]) || m;
    });
    s = s.replace(/\\([cvHur])\s+([A-Za-z])/g, function (m, acc, ch) {
      return (ACCENT_MAP[acc] && ACCENT_MAP[acc][ch]) || m;
    });

    // Unwrap nested formatting commands like \emph{{DNA}}
    s = unwrapTexFormatting(s);

    // Special letter/symbol macros
    s = s.replace(/\\(?:AA|aa|AE|ae|OE|oe|ss|[oOlL])(?![A-Za-z])|\{\\(?:AA|aa|AE|ae|OE|oe|ss|[oOlL])\}/g, function (m) {
      var key = m.charAt(0) === '{' ? m.slice(1, -1) : m;
      return SPECIAL_MACROS[key] || m;
    });
    s = s.replace(/\\[&%$#_]/g, function (m) {
      return SPECIAL_MACROS[m] || m;
    });
    s = s.replace(/\\~(?:\{\})?/g, '~');

    // Remove BibTeX grouping braces
    s = s.replace(/[{}]/g, '');

    // Restore literal escaped braces
    s = s.replace(/\uE001/g, '{').replace(/\uE002/g, '}');

    // Typographic dashes and non-breaking spaces (prose only)
    s = s.replace(/---/g, '\u2014').replace(/--/g, '\u2013').replace(/~/g, ' ');
    return s.replace(/\s+/g, ' ').trim();
  }

  /**
   * Dedicated decoder for URLs and DOIs: unwraps \url{...} and TeX escapes
   * without corrupting literal URI characters such as `--` or `~`.
   */
  function decodeIdentifier(raw) {
    if (!raw) return '';
    var s = unwrapTexFormatting(String(raw).trim());
    s = s.replace(/\\\{/g, LBRACE_SENTINEL).replace(/\\\}/g, RBRACE_SENTINEL);
    s = s.replace(/\\([&%$#_~])/g, '$1');
    s = s.replace(/\\textasciitilde(?:\{\})?/g, '~');
    s = s.replace(/[{}]/g, '');
    s = s.replace(/\uE001/g, '{').replace(/\uE002/g, '}');
    return s.trim();
  }

  function isFullyBraced(s) {
    var trimmed = s.trim();
    if (trimmed.length < 2 || trimmed.charAt(0) !== '{' || trimmed.charAt(trimmed.length - 1) !== '}') {
      return false;
    }
    var depth = 0;
    for (var i = 0; i < trimmed.length; i++) {
      var ch = trimmed.charAt(i);
      if (ch === '\\' && i + 1 < trimmed.length) {
        i++;
        continue;
      }
      if (ch === '{') depth++;
      else if (ch === '}') {
        depth--;
        if (depth === 0 && i < trimmed.length - 1) return false;
      }
    }
    return depth === 0;
  }

  function splitTopLevel(str, separatorRegex) {
    var parts = [];
    var depth = 0;
    var start = 0;
    for (var i = 0; i < str.length; i++) {
      var ch = str.charAt(i);
      if (ch === '\\' && i + 1 < str.length) {
        i++;
        continue;
      }
      if (ch === '{') depth++;
      else if (ch === '}' && depth > 0) depth--;
      else if (depth === 0) {
        var slice = str.slice(i);
        var match = slice.match(separatorRegex);
        if (match && match.index === 0) {
          parts.push(str.slice(start, i));
          i += match[0].length - 1;
          start = i + 1;
        }
      }
    }
    parts.push(str.slice(start));
    return parts;
  }

  function tokenizeProtectedWords(raw) {
    var tokens = [];
    var cur = '';
    var depth = 0;
    for (var i = 0; i < raw.length; i++) {
      var ch = raw.charAt(i);
      if (ch === '\\' && i + 1 < raw.length) {
        cur += ch + raw.charAt(i + 1);
        i++;
        continue;
      }
      if (ch === '{') {
        depth++;
        cur += ch;
      } else if (ch === '}' && depth > 0) {
        depth--;
        cur += ch;
      } else if (/\s/.test(ch) && depth === 0) {
        if (cur) {
          tokens.push(cur);
          cur = '';
        }
      } else {
        cur += ch;
      }
    }
    if (cur) tokens.push(cur);
    return tokens;
  }

  function parseBibtexPerson(rawPart) {
    var trimmed = rawPart.trim();
    if (!trimmed) return null;

    // Whole-braced corporate / institutional author: {World Health Organization}, {Smith and Jones LLP}
    if (isFullyBraced(trimmed)) {
      var lit = decodeLatex(trimmed.slice(1, -1));
      return lit ? { literal: lit } : null;
    }

    // Comma forms: "von Last, First" or "von Last, Jr., First"
    var commaParts = splitTopLevel(trimmed, /^\s*,\s*/).map(function (p) { return p.trim(); });
    if (commaParts.length >= 2) {
      var rawFamTokens = tokenizeProtectedWords(commaParts[0]);
      var suffix = '';
      var given = '';
      if (commaParts.length === 2) {
        given = decodeLatex(commaParts[1]);
      } else {
        suffix = decodeLatex(commaParts[1]);
        given = decodeLatex(commaParts.slice(2).join(' '));
      }
      var particles = [];
      while (rawFamTokens.length > 1 && !isFullyBraced(rawFamTokens[0])) {
        var decodedTok = decodeLatex(rawFamTokens[0]);
        if (PARTICLES[decodedTok.toLowerCase()]) {
          particles.push(decodedTok);
          rawFamTokens.shift();
        } else {
          break;
        }
      }
      var family = rawFamTokens.map(decodeLatex).filter(Boolean).join(' ');
      if (!family && !given) return null;
      var obj = { family: family || given, given: family ? given : '' };
      if (particles.length) obj.nonDroppingParticle = particles.join(' ');
      if (suffix) obj.suffix = suffix;
      return obj;
    }

    // "First [von] Last" respecting brace-protected multi-word surnames like "Juan {García Márquez}"
    var rawTokens = tokenizeProtectedWords(trimmed);
    var decoded = rawTokens.map(function (tok) {
      return { raw: tok, text: decodeLatex(tok), braced: isFullyBraced(tok) };
    }).filter(function (t) { return Boolean(t.text); });

    if (decoded.length === 0) return null;
    if (decoded.length === 1) {
      return { literal: decoded[0].text };
    }

    var particleIdx = -1;
    for (var i = 1; i < decoded.length - 1; i++) {
      if (!decoded[i].braced && PARTICLES[decoded[i].text.toLowerCase()]) {
        particleIdx = i;
        break;
      }
    }
    if (particleIdx > 0) {
      var givenPart = decoded.slice(0, particleIdx).map(function (t) { return t.text; }).join(' ');
      var pTokens = [];
      var idx = particleIdx;
      while (idx < decoded.length - 1 && !decoded[idx].braced && PARTICLES[decoded[idx].text.toLowerCase()]) {
        pTokens.push(decoded[idx].text);
        idx++;
      }
      var famPart = decoded.slice(idx).map(function (t) { return t.text; }).join(' ');
      var person = { family: famPart, given: givenPart };
      if (pTokens.length) person.nonDroppingParticle = pTokens.join(' ');
      return person;
    }

    return {
      family: decoded[decoded.length - 1].text,
      given: decoded.slice(0, -1).map(function (t) { return t.text; }).join(' ')
    };
  }

  function parseBibtexAuthors(raw) {
    if (!raw || !String(raw).trim()) return [];
    var parts = splitTopLevel(String(raw), /^\s+and\s+/i);
    var out = [];
    for (var i = 0; i < parts.length; i++) {
      var p = parseBibtexPerson(parts[i]);
      if (p) out.push(p);
    }
    return out;
  }

  function parseMonth(raw) {
    if (raw === undefined || raw === null) return null;
    var key = String(raw).trim().toLowerCase().replace(/[^a-z0-9]/g, '');
    return MONTH_MAP[key] || null;
  }

  function parseYearAndSuffix(raw) {
    if (raw === undefined || raw === null) return { year: null, suffix: '' };
    var s = decodeLatex(String(raw));
    var m = s.match(/\b(\d{3,4})([a-z])?\b/i);
    if (!m) return { year: null, suffix: '' };
    var y = parseInt(m[1], 10);
    if (isNaN(y) || y < 1 || y > 2999) return { year: null, suffix: '' };
    return { year: y, suffix: m[2] ? m[2].toLowerCase() : '' };
  }

  function parseDateFields(fields) {
    var ys = parseYearAndSuffix(fields.year);
    var year = ys.year;
    var yearSuffix = ys.suffix;
    var month = parseMonth(fields.month);
    var day = null;
    var dateRaw = decodeLatex(fields.date || fields.year || '');

    if (fields.date) {
      var cleanDate = decodeLatex(fields.date);
      var iso = cleanDate.match(/^(\d{3,4})([a-z])?(?:-(\d{1,2})(?:-(\d{1,2}))?)?/i);
      if (iso) {
        if (!year) year = parseInt(iso[1], 10);
        if (!yearSuffix && iso[2]) yearSuffix = iso[2].toLowerCase();
        if (!month && iso[3]) {
          var mNum = parseInt(iso[3], 10);
          if (mNum >= 1 && mNum <= 12) month = mNum;
        }
        if (iso[4]) {
          var dNum = parseInt(iso[4], 10);
          if (dNum >= 1 && dNum <= 31) day = dNum;
        }
      } else if (!year) {
        var ys2 = parseYearAndSuffix(cleanDate);
        year = ys2.year;
        if (!yearSuffix) yearSuffix = ys2.suffix;
      }
    }

    var dateLabel = year ? (String(year) + yearSuffix) : dateRaw;
    return {
      year: year,
      yearSuffix: yearSuffix,
      month: month,
      day: day,
      dateRaw: dateRaw,
      dateLabel: dateLabel
    };
  }

  function looksLikeNextEntryBoundary(src, idx) {
    if (src.charAt(idx) !== '@') return false;
    if (idx > 0 && src.charAt(idx - 1) !== '\n' && src.charAt(idx - 1) !== '\r') return false;
    return /^@[A-Za-z][A-Za-z0-9_-]*\s*[{(]/.test(src.slice(idx, idx + 40));
  }

  function readBracedValue(src, pos, allowEntryRecovery) {
    var i = pos + 1;
    var depth = 1;
    while (i < src.length && depth > 0) {
      if (allowEntryRecovery && looksLikeNextEntryBoundary(src, i)) {
        return { value: src.slice(pos + 1, i).trim(), nextPos: i, closed: false, hitNextEntry: true };
      }
      var ch = src.charAt(i);
      if (ch === '\\' && i + 1 < src.length) {
        i += 2;
        continue;
      }
      if (ch === '{') depth++;
      else if (ch === '}') depth--;
      i++;
    }
    var closed = depth === 0;
    var content = closed ? src.slice(pos + 1, i - 1) : src.slice(pos + 1);
    return { value: content, nextPos: i, closed: closed, hitNextEntry: false };
  }

  function readQuotedValue(src, pos, allowEntryRecovery) {
    var i = pos + 1;
    var braceDepth = 0;
    var closed = false;
    while (i < src.length) {
      if (allowEntryRecovery && looksLikeNextEntryBoundary(src, i)) {
        return { value: src.slice(pos + 1, i).trim(), nextPos: i, closed: false, hitNextEntry: true };
      }
      var ch = src.charAt(i);
      if (ch === '\\' && i + 1 < src.length) {
        i += 2;
        continue;
      }
      if (ch === '{') braceDepth++;
      else if (ch === '}' && braceDepth > 0) braceDepth--;
      else if (ch === '"' && braceDepth === 0) {
        closed = true;
        i++;
        break;
      }
      i++;
    }
    var content = closed ? src.slice(pos + 1, i - 1) : src.slice(pos + 1);
    return { value: content, nextPos: i, closed: closed, hitNextEntry: false };
  }

  function readFieldValue(src, pos, strings) {
    var parts = [];
    var i = pos;
    var unclosed = false;
    var hitNextEntry = false;

    while (i < src.length) {
      while (i < src.length && /\s/.test(src.charAt(i))) i++;
      if (i >= src.length) break;

      var ch = src.charAt(i);
      if (ch === '{') {
        var br = readBracedValue(src, i, true);
        parts.push(br.value);
        i = br.nextPos;
        if (!br.closed) unclosed = true;
        if (br.hitNextEntry) { hitNextEntry = true; break; }
      } else if (ch === '"') {
        var qr = readQuotedValue(src, i, true);
        parts.push(qr.value);
        i = qr.nextPos;
        if (!qr.closed) unclosed = true;
        if (qr.hitNextEntry) { hitNextEntry = true; break; }
      } else {
        var start = i;
        while (i < src.length && !/[\s,#})]/.test(src.charAt(i))) i++;
        var bare = src.slice(start, i);
        var macroKey = bare.toLowerCase();
        if (Object.prototype.hasOwnProperty.call(strings, macroKey)) {
          parts.push(strings[macroKey]);
        } else {
          parts.push(bare);
        }
      }

      while (i < src.length && /\s/.test(src.charAt(i))) i++;
      if (i < src.length && src.charAt(i) === '#') {
        i++;
        continue;
      }
      break;
    }

    return { value: parts.join(''), nextPos: i, unclosed: unclosed, hitNextEntry: hitNextEntry };
  }

  function parseBibtex(input, sourcePath, options) {
    var src = stripBom(input || '');
    var opts = options || {};
    var truncated = Boolean(opts.truncated);
    var rawEntries = [];
    var warnings = [];
    var strings = {
      jan: 'January', feb: 'February', mar: 'March', apr: 'April',
      may: 'May', jun: 'June', jul: 'July', aug: 'August',
      sep: 'September', oct: 'October', nov: 'November', dec: 'December'
    };

    var i = 0;
    var len = src.length;
    var autoIdx = 0;

    while (i < len) {
      var atIdx = src.indexOf('@', i);
      if (atIdx === -1) break;
      i = atIdx + 1;

      var typeStart = i;
      while (i < len && /[A-Za-z0-9_-]/.test(src.charAt(i))) i++;
      var rawType = src.slice(typeStart, i).toLowerCase();
      while (i < len && /\s/.test(src.charAt(i))) i++;

      if (!rawType || i >= len) continue;
      var openDelim = src.charAt(i);
      if (openDelim !== '{' && openDelim !== '(') continue;
      var closeDelim = openDelim === '{' ? '}' : ')';
      i++;

      if (rawType === 'comment' || rawType === 'preamble') {
        var d = 1;
        while (i < len && d > 0) {
          var cc = src.charAt(i);
          if (cc === '\\' && i + 1 < len) { i += 2; continue; }
          if (cc === openDelim) d++;
          else if (cc === closeDelim) d--;
          i++;
        }
        continue;
      }

      if (rawType === 'string') {
        while (i < len && /\s/.test(src.charAt(i))) i++;
        var kStart = i;
        while (i < len && /[A-Za-z0-9_:-]/.test(src.charAt(i))) i++;
        var sKey = src.slice(kStart, i).toLowerCase();
        while (i < len && /\s/.test(src.charAt(i))) i++;
        if (i < len && src.charAt(i) === '=') {
          i++;
          var valRes = readFieldValue(src, i, strings);
          i = valRes.nextPos;
          if (sKey) strings[sKey] = valRes.value;
        }
        while (i < len && src.charAt(i) !== closeDelim && !looksLikeNextEntryBoundary(src, i)) i++;
        if (i < len && src.charAt(i) === closeDelim) i++;
        continue;
      }

      while (i < len && /\s/.test(src.charAt(i))) i++;
      var keyStart = i;
      while (i < len && src.charAt(i) !== ',' && src.charAt(i) !== closeDelim && !/\s/.test(src.charAt(i))) {
        i++;
      }
      var citationKey = src.slice(keyStart, i).trim();
      while (i < len && /\s/.test(src.charAt(i))) i++;
      if (i < len && src.charAt(i) === ',') i++;

      var fields = {};
      var closedEntry = false;

      while (i < len) {
        while (i < len && /[\s,]/.test(src.charAt(i))) i++;
        if (i >= len) break;
        if (src.charAt(i) === closeDelim) {
          closedEntry = true;
          i++;
          break;
        }
        if (looksLikeNextEntryBoundary(src, i)) {
          warnings.push('Unclosed BibTeX entry near key "' + (citationKey || 'unknown') + '"');
          break;
        }

        var fStart = i;
        while (i < len && /[A-Za-z0-9_:-]/.test(src.charAt(i))) i++;
        var fieldName = src.slice(fStart, i).toLowerCase();
        while (i < len && /\s/.test(src.charAt(i))) i++;

        if (!fieldName || i >= len || src.charAt(i) !== '=') {
          while (i < len && src.charAt(i) !== ',' && src.charAt(i) !== closeDelim && !looksLikeNextEntryBoundary(src, i)) i++;
          continue;
        }
        i++;
        var fv = readFieldValue(src, i, strings);
        i = fv.nextPos;
        if (fv.unclosed) {
          warnings.push('Unclosed field "' + fieldName + '" in entry "' + (citationKey || 'unknown') + '"');
        }
        fields[fieldName] = fv.value;
        if (fv.hitNextEntry) {
          break;
        }
      }

      if (!closedEntry) {
        if (truncated && i >= len) {
          warnings.push('Dropped incomplete final BibTeX entry "' + (citationKey || 'unknown') + '" at truncation boundary');
          continue;
        }
        if (i >= len) {
          warnings.push('Reached EOF before closing entry "' + (citationKey || 'unknown') + '"');
        }
      }

      var generatedKey = false;
      if (!citationKey) {
        autoIdx++;
        citationKey = 'ref-' + autoIdx;
        generatedKey = true;
      }

      rawEntries.push({
        rawType: rawType,
        citationKey: citationKey,
        generatedKey: generatedKey,
        fields: fields
      });
    }

    // Build lookup for crossref inheritance
    var byKey = {};
    for (var b = 0; b < rawEntries.length; b++) {
      var rk = rawEntries[b].citationKey.toLowerCase();
      if (!byKey[rk]) byKey[rk] = rawEntries[b];
    }

    var inheritFields = ['booktitle', 'journal', 'journaltitle', 'publisher', 'year', 'date', 'editor', 'series', 'address', 'location'];
    var keyCounts = {};
    var entries = [];

    for (var eIdx = 0; eIdx < rawEntries.length; eIdx++) {
      var rawEntry = rawEntries[eIdx];
      var f = Object.assign({}, rawEntry.fields);

      if (f.crossref) {
        var parentKey = decodeLatex(f.crossref).toLowerCase();
        var parent = byKey[parentKey];
        if (parent) {
          for (var ih = 0; ih < inheritFields.length; ih++) {
            var fn = inheritFields[ih];
            if (!f[fn] && parent.fields[fn]) f[fn] = parent.fields[fn];
          }
          if (!f.booktitle && parent.fields.title) {
            f.booktitle = parent.fields.title;
          }
        }
      }

      // Preserve distinct creator roles (never silently promote editors into authors)
      var authors = parseBibtexAuthors(f.author || '');
      var editors = parseBibtexAuthors(f.editor || '');
      var issued = parseDateFields(f);
      var title = decodeLatex(f.title || f.shorttitle || '');
      var venue = decodeLatex(f.journal || f.journaltitle || f.booktitle || f.court || f.institution || f.school || f.publisher || '');
      var court = decodeLatex(f.court || f.authority || '');
      var section = decodeLatex(f.section || '');

      if (!title && authors.length === 0 && editors.length === 0 && !venue) {
        warnings.push('Skipped empty BibTeX entry "' + rawEntry.citationKey + '"');
        continue;
      }

      var keyLower = rawEntry.citationKey.toLowerCase();
      keyCounts[keyLower] = (keyCounts[keyLower] || 0) + 1;
      var occ = keyCounts[keyLower];
      if (occ > 1) {
        warnings.push('Duplicate citation key "' + rawEntry.citationKey + '" in ' + (sourcePath || 'BibTeX input'));
      }

      var stableId = (sourcePath || '') + '::bib::' + (rawEntry.generatedKey ? ('auto:' + eIdx) : (rawEntry.citationKey + ':' + occ));

      entries.push({
        id: stableId,
        citationKey: rawEntry.citationKey,
        type: BIBTEX_TYPE_TO_CSL[rawEntry.rawType] || 'document',
        rawType: rawEntry.rawType,
        title: title || rawEntry.citationKey,
        authors: authors,
        editors: editors,
        year: issued.year,
        yearSuffix: issued.yearSuffix,
        month: issued.month,
        day: issued.day,
        dateRaw: issued.dateRaw,
        dateLabel: issued.dateLabel,
        accessedRaw: decodeLatex(f.urldate || ''),
        venue: venue,
        court: court,
        section: section,
        volume: decodeLatex(f.volume || ''),
        issue: decodeLatex(f.number || f.issue || ''),
        pages: decodeLatex(f.pages || ''),
        publisher: decodeLatex(f.publisher || ''),
        doi: decodeIdentifier(f.doi || ''),
        url: decodeIdentifier(f.url || ''),
        abstractText: decodeLatex(f.abstract || f.note || ''),
        sourcePath: sourcePath || '',
        sourceFormat: 'bibtex'
      });
    }

    return { references: entries, warnings: warnings };
  }

  function normalizeCslPerson(p) {
    if (!p || typeof p !== 'object') return null;
    if (p.literal && String(p.literal).trim()) {
      return { literal: String(p.literal).trim() };
    }
    var family = p.family ? String(p.family).trim() : '';
    var given = p.given ? String(p.given).trim() : '';
    if (!family && !given) return null;
    var out = { family: family || given, given: family ? given : '' };
    if (p['dropping-particle'] && String(p['dropping-particle']).trim()) {
      out.droppingParticle = String(p['dropping-particle']).trim();
    }
    if (p['non-dropping-particle'] && String(p['non-dropping-particle']).trim()) {
      out.nonDroppingParticle = String(p['non-dropping-particle']).trim();
    }
    if (p.suffix && String(p.suffix).trim()) out.suffix = String(p.suffix).trim();
    return out;
  }

  function normalizeCslPeople(list) {
    if (!Array.isArray(list)) return [];
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var person = normalizeCslPerson(list[i]);
      if (person) out.push(person);
    }
    return out;
  }

  function normalizeZoteroCreators(creators, role) {
    if (!Array.isArray(creators)) return [];
    var out = [];
    for (var i = 0; i < creators.length; i++) {
      var c = creators[i];
      if (!c || typeof c !== 'object') continue;
      var ct = String(c.creatorType || 'author').toLowerCase();
      if (role === 'editor' && ct !== 'editor') continue;
      if (role === 'author' && ct === 'editor') continue;
      if (c.name && String(c.name).trim()) {
        out.push({ literal: String(c.name).trim() });
      } else if (c.lastName || c.firstName) {
        out.push({
          family: String(c.lastName || c.firstName || '').trim(),
          given: c.lastName ? String(c.firstName || '').trim() : ''
        });
      }
    }
    return out;
  }

  function parseCslDateObj(dateObj) {
    var year = null;
    var yearSuffix = '';
    var month = null;
    var day = null;
    var raw = '';
    var rangeEndYear = null;

    if (!dateObj || typeof dateObj !== 'object') {
      return { year: null, yearSuffix: '', month: null, day: null, dateRaw: '', dateLabel: '' };
    }
    if (Array.isArray(dateObj['date-parts']) && Array.isArray(dateObj['date-parts'][0])) {
      var dp = dateObj['date-parts'][0];
      if (dp[0] !== undefined && dp[0] !== null) {
        var ys = parseYearAndSuffix(dp[0]);
        year = ys.year;
        yearSuffix = ys.suffix;
      }
      if (dp[1] !== undefined && dp[1] !== null) {
        var m = parseInt(String(dp[1]), 10);
        if (!isNaN(m) && m >= 1 && m <= 12) month = m;
      }
      if (dp[2] !== undefined && dp[2] !== null) {
        var d = parseInt(String(dp[2]), 10);
        if (!isNaN(d) && d >= 1 && d <= 31) day = d;
      }
      raw = dp.join('-');
      if (Array.isArray(dateObj['date-parts'][1]) && dateObj['date-parts'][1][0] !== undefined) {
        var endYs = parseYearAndSuffix(dateObj['date-parts'][1][0]);
        if (endYs.year && endYs.year !== year) rangeEndYear = endYs.year;
      }
    }
    if (!year && dateObj.year !== undefined) {
      var ysObj = parseYearAndSuffix(dateObj.year);
      year = ysObj.year;
      yearSuffix = ysObj.suffix;
    }
    var fallbackStr = dateObj.literal || dateObj.raw || '';
    if (!year && fallbackStr) {
      var ysFb = parseYearAndSuffix(fallbackStr);
      year = ysFb.year;
      yearSuffix = ysFb.suffix;
    }
    if (!raw && fallbackStr) raw = String(fallbackStr).trim();

    var dateLabel = year
      ? (rangeEndYear ? (year + '\u2013' + rangeEndYear) : (String(year) + yearSuffix))
      : raw;

    return {
      year: year,
      yearSuffix: yearSuffix,
      month: month,
      day: day,
      dateRaw: raw,
      dateLabel: dateLabel
    };
  }

  function isZoteroNativeItem(obj) {
    return Boolean(obj && typeof obj === 'object' && typeof obj.itemType === 'string' && (Array.isArray(obj.creators) || obj.title));
  }

  function isStrongCslItem(obj) {
    if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return false;
    var signals = 0;
    if (typeof obj.type === 'string' && obj.type.trim()) signals++;
    if (Array.isArray(obj.author) || Array.isArray(obj.editor)) signals++;
    if ((obj.issued && typeof obj.issued === 'object') || (obj.accessed && typeof obj.accessed === 'object')) signals++;
    if (obj['container-title'] || obj['citation-key'] || obj.DOI || obj.ISBN || obj.ISSN) signals += 2;
    if (obj.title && (obj.publisher || obj.authority || obj.volume || obj.page || obj.URL)) signals++;
    return signals >= 2;
  }

  function parseCslJson(input, sourcePath, options) {
    var src = stripBom(input || '').trim();
    var opts = options || {};
    var warnings = [];
    if (!src) return { references: [], warnings: [] };

    var parsed;
    try {
      parsed = JSON.parse(src);
    } catch (e) {
      return {
        references: [],
        warnings: [
          opts.truncated
            ? 'Truncated JSON could not be parsed in ' + (sourcePath || 'input')
            : 'Invalid JSON in ' + (sourcePath || 'input')
        ],
        parseError: true
      };
    }

    var rawItems = null;
    if (Array.isArray(parsed)) {
      rawItems = parsed;
    } else if (parsed && typeof parsed === 'object') {
      if (Array.isArray(parsed.items)) rawItems = parsed.items;
      else if (Array.isArray(parsed.references)) rawItems = parsed.references;
      else if (isStrongCslItem(parsed) || isZoteroNativeItem(parsed)) rawItems = [parsed];
    }

    if (!rawItems) {
      return { references: [], warnings: [] };
    }

    var entries = [];
    var keyCounts = {};

    for (var i = 0; i < rawItems.length; i++) {
      var item = rawItems[i];
      if (!item || typeof item !== 'object' || Array.isArray(item)) continue;

      if (isZoteroNativeItem(item) && !isStrongCslItem(item)) {
        // Map Zotero / Better BibTeX native JSON cleanly
        var zKey = String(item.citationKey || item.citekey || item.key || ('zotero-' + (i + 1))).trim();
        var zAuthors = normalizeZoteroCreators(item.creators, 'author');
        var zEditors = normalizeZoteroCreators(item.creators, 'editor');
        var zDate = parseDateFields({ date: item.date || '' });
        var zKeyLow = zKey.toLowerCase();
        keyCounts[zKeyLow] = (keyCounts[zKeyLow] || 0) + 1;
        var zOcc = keyCounts[zKeyLow];
        if (zOcc > 1) warnings.push('Duplicate citation key "' + zKey + '" in ' + (sourcePath || 'JSON'));

        entries.push({
          id: (sourcePath || '') + '::zotero::' + zKey + ':' + zOcc,
          citationKey: zKey,
          type: ZOTERO_TYPE_TO_CSL[item.itemType] || 'document',
          rawType: item.itemType,
          title: stripCslMarkup(item.title || item.caseName || item.nameOfAct || zKey),
          authors: zAuthors,
          editors: zEditors,
          year: zDate.year,
          yearSuffix: zDate.yearSuffix,
          month: zDate.month,
          day: zDate.day,
          dateRaw: zDate.dateRaw,
          dateLabel: zDate.dateLabel,
          accessedRaw: String(item.accessDate || '').trim(),
          venue: stripCslMarkup(item.publicationTitle || item.bookTitle || item.proceedingsTitle || item.reporter || item.code || item.publisher || ''),
          court: stripCslMarkup(item.court || ''),
          section: stripCslMarkup(item.section || ''),
          volume: item.volume ? String(item.volume).trim() : (item.reporterVolume ? String(item.reporterVolume).trim() : (item.codeNumber ? String(item.codeNumber).trim() : '')),
          issue: item.issue ? String(item.issue).trim() : '',
          pages: item.pages ? String(item.pages).trim() : (item.firstPage ? String(item.firstPage).trim() : ''),
          publisher: item.publisher ? String(item.publisher).trim() : '',
          doi: item.DOI ? String(item.DOI).trim() : '',
          url: item.url ? String(item.url).trim() : '',
          abstractText: stripCslMarkup(item.abstractNote || ''),
          sourcePath: sourcePath || '',
          sourceFormat: 'zotero-json'
        });
        continue;
      }

      if (!isStrongCslItem(item)) continue;

      var hasExplicitKey = Boolean(item['citation-key'] || item.id);
      var citationKey = String(item['citation-key'] || item.id || ('csl-' + (i + 1))).trim();
      var authors = normalizeCslPeople(item.author);
      var editors = normalizeCslPeople(item.editor);
      // Strictly separate publication date (issued) from access date (accessed)
      var issued = parseCslDateObj(item.issued);
      var accessed = parseCslDateObj(item.accessed);
      var title = stripCslMarkup(item.title || item['title-short'] || citationKey);
      var venue = stripCslMarkup(
        item['container-title'] || item['container-title-short'] ||
        item.publisher || item['collection-title'] || ''
      );
      var court = stripCslMarkup(item.authority || item.jurisdiction || '');
      var section = stripCslMarkup(item.section || '');

      var keyLow = citationKey.toLowerCase();
      keyCounts[keyLow] = (keyCounts[keyLow] || 0) + 1;
      var occ = keyCounts[keyLow];
      if (occ > 1) {
        warnings.push('Duplicate citation key "' + citationKey + '" in ' + (sourcePath || 'CSL-JSON'));
      }

      var cslId = hasExplicitKey
        ? ((sourcePath || '') + '::csl::' + citationKey + ':' + occ)
        : ((sourcePath || '') + '::csl-anon::' + i + ':' + title.slice(0, 32));

      entries.push({
        id: cslId,
        citationKey: citationKey,
        type: String(item.type || 'document').trim(),
        rawType: String(item.type || 'document').trim(),
        title: title,
        authors: authors,
        editors: editors,
        year: issued.year,
        yearSuffix: issued.yearSuffix,
        month: issued.month,
        day: issued.day,
        dateRaw: issued.dateRaw,
        dateLabel: issued.dateLabel,
        accessedRaw: accessed.dateRaw,
        venue: venue,
        court: court,
        section: section,
        volume: item.volume !== undefined && item.volume !== null ? String(item.volume).trim() : '',
        issue: item.issue !== undefined && item.issue !== null ? String(item.issue).trim() : (item.number ? String(item.number).trim() : ''),
        pages: item.page ? String(item.page).trim() : '',
        publisher: item.publisher ? String(item.publisher).trim() : '',
        doi: item.DOI ? String(item.DOI).trim() : (item.doi ? String(item.doi).trim() : ''),
        url: item.URL ? String(item.URL).trim() : (item.url ? String(item.url).trim() : ''),
        abstractText: stripCslMarkup(item.abstract || item.note || ''),
        sourcePath: sourcePath || '',
        sourceFormat: 'csl-json'
      });
    }

    return { references: entries, warnings: warnings };
  }

  function isBibFilePath(path) {
    if (!path) return false;
    return /\.(?:bib|bibtex)$/i.test(String(path).trim());
  }

  function isExplicitCslPath(path) {
    if (!path) return false;
    return /\.csl\.json$/i.test(String(path).trim());
  }

  function isCslJsonCandidatePath(path) {
    if (!path) return false;
    var p = String(path).trim().toLowerCase();
    if (/(?:^|\/)(?:package|package-lock|tsconfig|jsconfig|manifest|composer|renovate|eslint|prettier|babel|vercel|netlify|tsconfig\.[\w-]+)\.json$/.test(p)) {
      return false;
    }
    if (/(?:^|\/)(?:l10n|locales|i18n|\.vscode|\.github)\//.test(p)) {
      return false;
    }
    return /\.json$/i.test(p);
  }

  function parseBibliography(content, sourcePath, options) {
    if (isBibFilePath(sourcePath)) {
      return parseBibtex(content, sourcePath, options);
    }
    if (isExplicitCslPath(sourcePath) || isCslJsonCandidatePath(sourcePath)) {
      return parseCslJson(content, sourcePath, options);
    }
    var trimmed = stripBom(content || '').trim();
    if (trimmed.charAt(0) === '[' || trimmed.charAt(0) === '{') {
      return parseCslJson(content, sourcePath, options);
    }
    return parseBibtex(content, sourcePath, options);
  }

  function foldText(s) {
    if (!s) return '';
    var str = String(s).toLowerCase();
    if (typeof str.normalize === 'function') {
      str = str.normalize('NFD').replace(/[\u0300-\u036f]/g, '');
    }
    return str;
  }

  function peopleSearchString(people) {
    if (!Array.isArray(people)) return '';
    return people.map(function (a) {
      if (a.literal) return a.literal;
      return [a.given, a.droppingParticle, a.nonDroppingParticle, a.family, a.suffix].filter(Boolean).join(' ');
    }).join(' ');
  }

  function searchReferences(references, query, options) {
    var list = Array.isArray(references) ? references : [];
    var opts = options || {};
    var sourceFilter = opts.sourcePath || '';
    var typeFilter = opts.type || '';
    var q = foldText(query || '').trim();
    var terms = q ? q.split(/\s+/).filter(Boolean) : [];

    var scored = [];
    for (var i = 0; i < list.length; i++) {
      var ref = list[i];
      if (sourceFilter && ref.sourcePath !== sourceFilter) continue;
      if (typeFilter && ref.type !== typeFilter) continue;

      if (terms.length === 0) {
        scored.push({ ref: ref, score: 0, idx: i });
        continue;
      }

      var keyFold = foldText(ref.citationKey);
      var authorFold = foldText(peopleSearchString(ref.authors) + ' ' + peopleSearchString(ref.editors));
      var titleFold = foldText(ref.title);
      var yearStr = foldText(ref.dateLabel || (ref.year ? String(ref.year) : ref.dateRaw));
      var venueFold = foldText(ref.venue + ' ' + (ref.court || ''));
      var doiFold = foldText(ref.doi);
      var haystack = [keyFold, authorFold, titleFold, yearStr, venueFold, doiFold].join(' ');

      var matchedAll = true;
      var score = 0;
      for (var t = 0; t < terms.length; t++) {
        var term = terms[t];
        if (haystack.indexOf(term) === -1) {
          matchedAll = false;
          break;
        }
        if (keyFold === term) score += 100;
        else if (keyFold.indexOf(term) === 0) score += 60;
        else if (keyFold.indexOf(term) !== -1) score += 40;
        if (authorFold.indexOf(term) !== -1) score += 35;
        if (yearStr === term) score += 30;
        if (titleFold.indexOf(term) !== -1) score += 25;
        if (venueFold.indexOf(term) !== -1 || doiFold.indexOf(term) !== -1) score += 10;
      }
      if (matchedAll) {
        scored.push({ ref: ref, score: score, idx: i });
      }
    }

    if (terms.length > 0) {
      scored.sort(function (a, b) {
        if (b.score !== a.score) return b.score - a.score;
        return a.idx - b.idx;
      });
    }

    return scored.map(function (s) { return s.ref; });
  }

  return {
    decodeLatex: decodeLatex,
    decodeIdentifier: decodeIdentifier,
    parseBibtexAuthors: parseBibtexAuthors,
    parseBibtex: parseBibtex,
    parseCslJson: parseCslJson,
    parseBibliography: parseBibliography,
    isBibFilePath: isBibFilePath,
    isExplicitCslPath: isExplicitCslPath,
    isCslJsonCandidatePath: isCslJsonCandidatePath,
    searchReferences: searchReferences,
    foldText: foldText
  };
});
