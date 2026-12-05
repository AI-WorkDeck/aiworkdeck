// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Pure citation helpers (no DOM, no host calls): parse BibTeX or CSL-JSON, search, format.
// Loaded by web/index.html as a classic script and by the offline tests through node:vm.
(function (root) {
  'use strict';

  // ---------- BibTeX ----------

  var ACCENTS = { '"': '̈', "'": '́', '`': '̀', '^': '̂', '~': '̃', 'c': '̧', '=': '̄', '.': '̇', 'u': '̆', 'v': '̌', 'H': '̋' };
  var MONTHS = { jan: '1', feb: '2', mar: '3', apr: '4', may: '5', jun: '6', jul: '7', aug: '8', sep: '9', oct: '10', nov: '11', dec: '12' };

  /** LaTeX-lite to plain text: common accents, escaped specials, dashes, then drop grouping braces. */
  function delatex(s) {
    var out = String(s)
      .replace(/\\([`'^"~=.]|[cuvH](?=[\s{]))\s*(?:\{\s*)?([A-Za-z])\}?/g, function (m, acc, ch) {
        return (ch + ACCENTS[acc]).normalize('NFC');
      })
      .replace(/\\([&%$#_{}])/g, '$1')
      .replace(/\\(ss|ae|AE|oe|OE|o|O|l|L|i)\b\s*/g, function (m, w) {
        return { ss: 'ß', ae: 'æ', AE: 'Æ', oe: 'œ', OE: 'Œ', o: 'ø', O: 'Ø', l: 'ł', L: 'Ł', i: 'ı' }[w];
      })
      .replace(/---/g, '—')
      .replace(/--/g, '–')
      .replace(/~/g, ' ');
    return out.replace(/[{}]/g, '').replace(/\s+/g, ' ').trim();
  }

  /** Split on a separator only at brace depth 0. */
  function splitTopLevel(s, re) {
    var parts = [];
    var depth = 0;
    var start = 0;
    for (var i = 0; i < s.length; i++) {
      var ch = s[i];
      if (ch === '{') depth++;
      else if (ch === '}') depth--;
      else if (depth === 0) {
        re.lastIndex = i;
        var m = re.exec(s);
        if (m && m.index === i) {
          parts.push(s.slice(start, i));
          i += m[0].length - 1;
          start = i + 1;
        }
      }
    }
    parts.push(s.slice(start));
    return parts;
  }

  /** "{Supreme Court of the United States}": one brace group around the whole name. */
  function wrappedInBraces(t) {
    if (t.charAt(0) !== '{' || t.charAt(t.length - 1) !== '}') return false;
    var depth = 0;
    for (var i = 0; i < t.length; i++) {
      if (t[i] === '{') depth++;
      else if (t[i] === '}') depth--;
      if (depth === 0 && i < t.length - 1) return false;
    }
    return true;
  }

  function parseBibName(raw) {
    var t = raw.trim();
    if (wrappedInBraces(t)) {
      return { literal: delatex(t) };
    }
    var commaParts = splitTopLevel(t, /,/y);
    if (commaParts.length >= 2) {
      return { family: delatex(commaParts[0]), given: delatex(commaParts.slice(commaParts.length === 3 ? 2 : 1).join(' ')) };
    }
    var words = splitTopLevel(t, /\s+/y).filter(Boolean);
    if (words.length === 1) return { family: delatex(words[0]), given: '' };
    // "Ludwig van Beethoven": lowercase particles join the family name.
    var k = words.length - 1;
    while (k > 1 && /^[a-z]/.test(words[k - 1])) k--;
    return { family: delatex(words.slice(k).join(' ')), given: delatex(words.slice(0, k).join(' ')) };
  }

  /** Read one field value starting at i: {braced}, "quoted", number or macro, joined with #. */
  function readValue(src, i, strings) {
    var out = '';
    for (;;) {
      while (/\s/.test(src[i])) i++;
      var ch = src[i];
      if (ch === '{') {
        var depth = 1;
        var j = i + 1;
        while (j < src.length && depth > 0) {
          if (src[j] === '\\') { j += 2; continue; }
          if (src[j] === '{') depth++;
          else if (src[j] === '}') depth--;
          j++;
        }
        out += src.slice(i + 1, j - 1);
        i = j;
      } else if (ch === '"') {
        var d = 0;
        var k = i + 1;
        while (k < src.length) {
          if (src[k] === '\\') { k += 2; continue; }
          if (src[k] === '{') d++;
          else if (src[k] === '}') d--;
          else if (src[k] === '"' && d === 0) break;
          k++;
        }
        out += src.slice(i + 1, k);
        i = k + 1;
      } else {
        var m = /^[A-Za-z0-9_:.+-]+/.exec(src.slice(i));
        if (!m) break;
        var word = m[0];
        var lw = word.toLowerCase();
        out += Object.prototype.hasOwnProperty.call(strings, lw) ? strings[lw]
          : Object.prototype.hasOwnProperty.call(MONTHS, lw) ? MONTHS[lw] : word;
        i += word.length;
      }
      while (/\s/.test(src[i])) i++;
      if (src[i] === '#') { i++; continue; }
      return { value: out, next: i };
    }
    return { value: out, next: i };
  }

  /** Parse a .bib file into normalized items. Malformed entries are skipped, not guessed. */
  function parseBibtex(src) {
    var items = [];
    var strings = {};
    var re = /@\s*([A-Za-z]+)\s*[{(]/g;
    var m;
    while ((m = re.exec(src))) {
      var type = m[1].toLowerCase();
      var i = re.lastIndex;
      if (type === 'comment' || type === 'preamble') continue;
      var fields = {};
      var key = '';
      if (type !== 'string') {
        var km = /^\s*([^,\s{}()]+)\s*,/.exec(src.slice(i));
        if (!km) continue;
        key = km[1];
        i += km[0].length;
      }
      for (;;) {
        var fm = /^\s*([A-Za-z][\w:.+-]*)\s*=/.exec(src.slice(i));
        if (!fm) break;
        var v = readValue(src, i + fm[0].length, strings);
        fields[fm[1].toLowerCase()] = v.value;
        i = v.next;
        if (src[i] === ',') i++;
        else break;
      }
      re.lastIndex = i;
      if (type === 'string') {
        Object.keys(fields).forEach(function (k) { strings[k] = fields[k]; });
        continue;
      }
      items.push(fromBib(type, key, fields));
    }
    return items;
  }

  function fromBib(type, key, f) {
    var names = f.author || f.editor || '';
    var authors = names ? splitTopLevel(names, /\s+and\s+/iy).map(parseBibName) : [];
    var year = f.year || (/\d{4}/.exec(f.date || '') || [''])[0];
    return {
      id: key,
      type: type,
      title: delatex(f.title || ''),
      authors: authors,
      year: delatex(year),
      container: delatex(f.journal || f.journaltitle || f.booktitle || ''),
      volume: delatex(f.volume || ''),
      issue: delatex(f.number || f.issue || ''),
      pages: delatex(f.pages || ''),
      publisher: delatex(f.publisher || f.institution || f.school || ''),
      doi: delatex(f.doi || ''),
      url: delatex(f.url || '')
    };
  }

  // ---------- CSL-JSON (Zotero "Export Library... > CSL JSON") ----------

  var CSL_TYPES = { 'article-journal': 'article', book: 'book', chapter: 'incollection', 'paper-conference': 'inproceedings', report: 'techreport', thesis: 'phdthesis', webpage: 'misc', legal_case: 'misc', legislation: 'misc' };

  function parseCslJson(text) {
    var data = JSON.parse(text);
    var list = Array.isArray(data) ? data : (data && Array.isArray(data.items) ? data.items : []);
    return list.filter(function (x) { return x && typeof x === 'object'; }).map(function (x) {
      var issued = x.issued || {};
      var parts = issued['date-parts'] && issued['date-parts'][0];
      var year = parts && parts[0] ? String(parts[0]) : (/\d{4}/.exec(issued.raw || issued.literal || '') || [''])[0];
      var authors = (x.author || x.editor || []).map(function (a) {
        return a.literal ? { literal: String(a.literal) }
          : { family: String(a.family || ''), given: String(a.given || '') };
      });
      return {
        id: String(x.id || x['citation-key'] || ''),
        type: CSL_TYPES[x.type] || 'misc',
        title: String(x.title || ''),
        authors: authors,
        year: year,
        container: String(x['container-title'] || ''),
        volume: String(x.volume || ''),
        issue: String(x.issue || ''),
        pages: String(x.page || ''),
        publisher: String(x.publisher || ''),
        doi: String(x.DOI || ''),
        url: String(x.URL || '')
      };
    });
  }

  /** Pick the parser by file name: .json is CSL-JSON, everything else BibTeX. */
  function parseLibrary(name, text) {
    return /\.json$/i.test(name || '') ? parseCslJson(text) : parseBibtex(text);
  }

  // ---------- search ----------

  function fold(s) {
    return String(s || '').normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase();
  }

  function familyOf(a) {
    return a.literal || a.family || '';
  }

  /**
   * Every whitespace-separated term must match. Plain terms match author names, year or title;
   * author:/year:/title: prefixes restrict a term to that field. Sorted newest first, then by author.
   */
  function search(items, query) {
    var terms = String(query || '').trim().split(/\s+/).filter(Boolean).map(function (t) {
      var m = /^(author|year|title):(.+)$/i.exec(t);
      return m ? { field: m[1].toLowerCase(), text: fold(m[2]) } : { field: null, text: fold(t) };
    });
    var hits = items.filter(function (it) {
      var author = fold(it.authors.map(function (a) { return familyOf(a) + ' ' + (a.given || ''); }).join(' '));
      var title = fold(it.title);
      var year = String(it.year || '');
      return terms.every(function (t) {
        if (t.field === 'author') return author.indexOf(t.text) >= 0;
        if (t.field === 'year') return year.indexOf(t.text) === 0;
        if (t.field === 'title') return title.indexOf(t.text) >= 0;
        return author.indexOf(t.text) >= 0 || title.indexOf(t.text) >= 0 || year === t.text;
      });
    });
    return hits.slice().sort(function (a, b) {
      return (String(b.year).localeCompare(String(a.year))) ||
        fold(familyOf(a.authors[0] || {})).localeCompare(fold(familyOf(b.authors[0] || {})));
    });
  }

  // ---------- formatting ----------

  function initials(given) {
    return String(given || '').split(/[\s]+/).filter(Boolean).map(function (g) {
      return g.split('-').map(function (p) { return p.charAt(0).toUpperCase() + '.'; }).join('-');
    }).join(' ');
  }

  function listJoin(names, and) {
    if (names.length <= 1) return names.join('');
    if (names.length === 2) return names[0] + (and === '&' ? ', & ' : ' and ') + names[1];
    return names.slice(0, -1).join(', ') + ', ' + (and === '&' ? '& ' : 'and ') + names[names.length - 1];
  }

  function endDot(s) {
    return /[.?!]$/.test(s) ? s : s + '.';
  }

  function doiLink(it) {
    if (it.doi) return 'https://doi.org/' + it.doi.replace(/^https?:\/\/(dx\.)?doi\.org\//i, '');
    return it.url || '';
  }

  function inText(it) {
    var fam = it.authors.map(familyOf);
    var who = fam.length === 0 ? it.title
      : fam.length === 1 ? fam[0]
        : fam.length === 2 ? fam[0] + ' & ' + fam[1]
          : fam[0] + ' et al.';
    return '(' + who + ', ' + (it.year || 'n.d.') + ')';
  }

  function apa(it) {
    var names = it.authors.map(function (a) {
      return a.literal || (a.family + (a.given ? ', ' + initials(a.given) : ''));
    });
    var out = (names.length ? endDot(listJoin(names, '&')) + ' ' : '') + '(' + (it.year || 'n.d.') + '). ';
    out += endDot(it.title);
    if (it.container) {
      out += ' ' + it.container;
      if (it.volume) out += ', ' + it.volume + (it.issue ? '(' + it.issue + ')' : '');
      if (it.pages) out += ', ' + it.pages;
      out += '.';
    } else if (it.publisher) {
      out += ' ' + endDot(it.publisher);
    }
    var link = doiLink(it);
    return link ? out + ' ' + link : out;
  }

  function chicago(it) {
    var names = it.authors.map(function (a, i) {
      if (a.literal) return a.literal;
      if (!a.given) return a.family;
      return i === 0 ? a.family + ', ' + a.given : a.given + ' ' + a.family;
    });
    // Chicago keeps the comma after an inverted first name even with two authors.
    var joined = names.length === 2 && it.authors[0].given && !it.authors[0].literal
      ? names[0] + ', and ' + names[1] : listJoin(names, 'and');
    var out = (names.length ? endDot(joined) + ' ' : '') + (it.year || 'n.d.') + '. ';
    if (it.container) {
      out += '“' + endDot(it.title) + '” ' + it.container;
      if (it.volume) out += ' ' + it.volume + (it.issue ? ' (' + it.issue + ')' : '');
      out += it.pages ? ': ' + it.pages + '.' : '.';
    } else {
      out += endDot(it.title) + (it.publisher ? ' ' + endDot(it.publisher) : '');
    }
    var link = doiLink(it);
    return link ? out + ' ' + link : out;
  }

  var STYLES = { intext: inText, apa: apa, chicago: chicago };

  function format(item, style) {
    return (STYLES[style] || inText)(item);
  }

  root.CitationKit = {
    parseBibtex: parseBibtex,
    parseCslJson: parseCslJson,
    parseLibrary: parseLibrary,
    search: search,
    format: format,
    styles: Object.keys(STYLES)
  };
})(typeof window !== 'undefined' ? window : globalThis);
