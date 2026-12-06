// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

(function (root, factory) {
  var api = factory();
  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (root) {
    root.AwdBibFormatter = api;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';

  var STYLES = ['apa', 'chicago', 'ieee', 'bluebook', 'gbt7714'];

  function normalizeStyle(style) {
    var s = String(style || 'apa').toLowerCase().trim();
    return STYLES.indexOf(s) !== -1 ? s : 'apa';
  }

  function isEastAsian(str) {
    return /[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af]/.test(str || '');
  }

  function isLatinWord(str) {
    return /^[A-Za-z\u00c0-\u024f'.-]+$/.test(str || '');
  }

  function fullSurname(person) {
    if (!person) return '';
    if (person.literal) return person.literal;
    return [person.nonDroppingParticle, person.family].filter(Boolean).join(' ').trim() || person.given || '';
  }

  function surnameWithDropping(person) {
    if (!person) return '';
    if (person.literal) return person.literal;
    return [person.droppingParticle, person.nonDroppingParticle, person.family].filter(Boolean).join(' ').trim() || person.given || '';
  }

  /**
   * Preserves hyphenation in compound given names (e.g. "Hans-Jürgen" -> "H.-J.")
   * and preserves non-Latin first names without stripping characters.
   */
  function initials(given) {
    if (!given) return '';
    if (isEastAsian(given)) return given;
    return String(given)
      .trim()
      .split(/\s+/)
      .filter(Boolean)
      .map(function (word) {
        if (!isLatinWord(word)) {
          var firstCh = Array.from(word)[0] || '';
          return firstCh ? firstCh + '.' : '';
        }
        return word
          .split('-')
          .filter(Boolean)
          .map(function (part) {
            var clean = part.replace(/^[^A-Za-z\u00c0-\u024f]+/, '');
            return clean ? clean.charAt(0).toUpperCase() + '.' : '';
          })
          .filter(Boolean)
          .join('-');
      })
      .filter(Boolean)
      .join(' ');
  }

  function formatPersonApa(p) {
    if (p.literal) return p.literal;
    var sur = fullSurname(p);
    if (!p.given) return sur;
    if (isEastAsian(sur) || isEastAsian(p.given)) return sur + p.given;
    var givenPart = [initials(p.given), p.droppingParticle].filter(Boolean).join(' ');
    var suffix = p.suffix ? ', ' + p.suffix : '';
    return sur + ', ' + givenPart + suffix;
  }

  function formatPersonNatural(p) {
    if (p.literal) return p.literal;
    var sur = surnameWithDropping(p);
    if (!p.given) return sur;
    if (isEastAsian(sur) || isEastAsian(p.given)) return sur + p.given;
    var base = [p.given, sur].filter(Boolean).join(' ');
    return p.suffix ? base + ', ' + p.suffix : base;
  }

  function formatPersonChicagoFirst(p) {
    if (p.literal) return p.literal;
    var sur = fullSurname(p);
    if (!p.given) return sur;
    if (isEastAsian(sur) || isEastAsian(p.given)) return sur + p.given;
    var givenPart = [p.given, p.droppingParticle].filter(Boolean).join(' ');
    return p.suffix ? sur + ', ' + givenPart + ', ' + p.suffix : sur + ', ' + givenPart;
  }

  function formatPersonIeee(p) {
    if (p.literal) return p.literal;
    var sur = surnameWithDropping(p);
    if (!p.given) return sur;
    if (isEastAsian(sur) || isEastAsian(p.given)) return sur + p.given;
    var base = [initials(p.given), sur].filter(Boolean).join(' ');
    return p.suffix ? base + ', ' + p.suffix : base;
  }

  function formatPersonGbt(p) {
    if (p.literal) return p.literal;
    var sur = surnameWithDropping(p);
    if (!p.given) return sur;
    if (isEastAsian(sur) || isEastAsian(p.given)) return sur + p.given;
    var initNoDot = initials(p.given).replace(/\./g, '').replace(/-/g, ' ');
    var upper = isLatinWord(sur.replace(/\s+/g, '')) ? sur.toUpperCase() : sur;
    return (upper + ' ' + initNoDot).replace(/\s+/g, ' ').trim();
  }

  function primaryCreators(ref) {
    if (!ref) return { list: [], isEditors: false };
    if (Array.isArray(ref.authors) && ref.authors.length > 0) {
      return { list: ref.authors, isEditors: false };
    }
    if (Array.isArray(ref.editors) && ref.editors.length > 0) {
      return { list: ref.editors, isEditors: true };
    }
    return { list: [], isEditors: false };
  }

  function formatAuthorList(authors, style) {
    if (!Array.isArray(authors) || authors.length === 0) return '';
    var st = normalizeStyle(style);
    if (st === 'apa') {
      var apa = authors.map(formatPersonApa);
      if (apa.length === 1) return apa[0];
      if (apa.length === 2) return apa[0] + ', & ' + apa[1];
      if (apa.length <= 20) return apa.slice(0, -1).join(', ') + ', & ' + apa[apa.length - 1];
      return apa.slice(0, 19).join(', ') + ', ... ' + apa[apa.length - 1];
    }
    if (st === 'chicago') {
      var first = formatPersonChicagoFirst(authors[0]);
      if (authors.length === 1) return first;
      var rest = authors.slice(1).map(formatPersonNatural);
      if (authors.length === 2) return first + ', and ' + rest[0];
      return first + ', ' + rest.slice(0, -1).join(', ') + ', and ' + rest[rest.length - 1];
    }
    if (st === 'ieee') {
      var ie = authors.map(formatPersonIeee);
      if (ie.length === 1) return ie[0];
      if (ie.length === 2) return ie[0] + ' and ' + ie[1];
      if (ie.length > 6) return ie[0] + ' et al.';
      return ie.slice(0, -1).join(', ') + ', and ' + ie[ie.length - 1];
    }
    if (st === 'bluebook') {
      var bb = authors.map(formatPersonNatural);
      if (bb.length === 1) return bb[0];
      if (bb.length === 2) return bb[0] + ' & ' + bb[1];
      return bb[0] + ' et al.';
    }
    if (st === 'gbt7714') {
      var gbt = authors.map(formatPersonGbt);
      if (gbt.length <= 3) return gbt.join(', ');
      var etAl = isEastAsian(gbt[0]) ? ', 等' : ', et al.';
      return gbt.slice(0, 3).join(', ') + etAl;
    }
    return authors.map(formatPersonNatural).join(', ');
  }

  function formatCreatorBlock(ref, style) {
    var pc = primaryCreators(ref);
    if (pc.list.length === 0) return '';
    var text = formatAuthorList(pc.list, style);
    if (!pc.isEditors) return text;
    var plural = pc.list.length > 1;
    if (style === 'apa') return text + (plural ? ' (Eds.)' : ' (Ed.)');
    if (style === 'chicago') return text + (plural ? ', eds.' : ', ed.');
    if (style === 'ieee') return text + (plural ? ', Eds.' : ', Ed.');
    if (style === 'bluebook') return text + (plural ? ' eds.' : ' ed.');
    if (style === 'gbt7714') return isEastAsian(text) ? text + ' 编' : text + (plural ? ', eds.' : ', ed.');
    return text;
  }

  function formatInlineAuthors(ref, style) {
    var pc = primaryCreators(ref);
    var creators = pc.list;
    if (creators.length === 0) {
      return ref.title || ref.citationKey;
    }
    var first = isEastAsian(fullSurname(creators[0])) && creators[0].given
      ? (fullSurname(creators[0]) + creators[0].given)
      : fullSurname(creators[0]);
    if (creators.length === 1) return first;
    if (creators.length === 2) {
      var second = isEastAsian(fullSurname(creators[1])) && creators[1].given
        ? (fullSurname(creators[1]) + creators[1].given)
        : fullSurname(creators[1]);
      var joiner = (style === 'apa' || style === 'bluebook')
        ? ' & '
        : (isEastAsian(first) ? '、' : ' and ');
      return first + joiner + second;
    }
    return isEastAsian(first) ? first + '等' : first + ' et al.';
  }

  function dateDisplay(ref) {
    if (ref.dateLabel) return ref.dateLabel;
    if (ref.year) return String(ref.year) + (ref.yearSuffix || '');
    return 'n.d.';
  }

  function cleanLocator(locator) {
    return locator ? String(locator).trim() : '';
  }

  function ensurePeriod(s) {
    var t = String(s || '').trim();
    if (!t) return '';
    return /[.!?。？！]$/.test(t) ? t : t + '.';
  }

  function doiOrUrl(ref) {
    if (ref.doi) {
      return /^https?:\/\//i.test(ref.doi) ? ref.doi : 'https://doi.org/' + ref.doi;
    }
    return ref.url || '';
  }

  function formatBluebookCase(ref, locator) {
    var loc = cleanLocator(locator);
    var parenParts = [];
    if (ref.court) parenParts.push(ref.court);
    if (ref.year) parenParts.push(String(ref.year));
    var paren = parenParts.length ? ' (' + parenParts.join(' ') + ')' : '';

    var reporterParts = [ref.volume, ref.venue, ref.pages].filter(Boolean);
    var reporter = reporterParts.join(' ');
    if (reporter && loc) {
      reporter += ', ' + loc;
    } else if (!reporter && loc) {
      reporter = 'at ' + loc;
    }
    var head = ref.title || ref.citationKey;
    return reporter ? (head + ', ' + reporter + paren) : (head + paren);
  }

  function formatBluebookStatute(ref, locator) {
    var loc = cleanLocator(locator);
    var codeParts = [];
    if (ref.volume) codeParts.push(ref.volume);
    if (ref.venue) codeParts.push(ref.venue);
    var sec = loc || ref.section;
    if (sec) {
      codeParts.push(/^[§\u00a7]|^sec\./i.test(sec) ? sec : '\u00a7 ' + sec);
    }
    var paren = ref.year ? ' (' + ref.year + ')' : '';
    var codeStr = codeParts.join(' ');
    if (ref.title && codeStr) return ref.title + ', ' + codeStr + paren;
    return (codeStr || ref.title || ref.citationKey) + paren;
  }

  function formatInlineCore(ref, style, locator, index) {
    var st = normalizeStyle(style);
    var loc = cleanLocator(locator);
    var yr = dateDisplay(ref);

    if (st === 'ieee' || st === 'gbt7714') {
      var tag = typeof index === 'number' && index > 0 ? String(index) : ref.citationKey;
      return loc ? tag + ', ' + loc : tag;
    }

    if (st === 'bluebook') {
      if (ref.type === 'legal_case') return formatBluebookCase(ref, loc);
      if (ref.type === 'legislation') return formatBluebookStatute(ref, loc);
      var bbAuthor = formatInlineAuthors(ref, 'bluebook');
      var bbCite = [ref.volume, ref.venue, ref.pages].filter(Boolean).join(' ');
      var bbParts = [];
      if (primaryCreators(ref).list.length > 0) bbParts.push(bbAuthor);
      bbParts.push(ref.title);
      if (bbCite) bbParts.push(bbCite);
      if (loc) bbParts.push(loc);
      return bbParts.join(', ') + (ref.year ? ' (' + ref.year + ')' : '');
    }

    if (st === 'chicago') {
      var cAuthor = formatInlineAuthors(ref, 'chicago');
      return loc ? cAuthor + ' ' + yr + ', ' + loc : cAuthor + ' ' + yr;
    }

    // APA 7th
    var aAuthor = formatInlineAuthors(ref, 'apa');
    return loc ? aAuthor + ', ' + yr + ', ' + loc : aAuthor + ', ' + yr;
  }

  function formatInlineCitation(ref, style, options) {
    if (!ref) return '';
    var st = normalizeStyle(style);
    var opts = options || {};
    var core = formatInlineCore(ref, st, opts.locator, opts.index);
    if (st === 'ieee' || st === 'gbt7714') return '[' + core + ']';
    if (st === 'bluebook') return core;
    return '(' + core + ')';
  }

  function formatNumberedGroup(nums, style) {
    var sorted = nums.slice().sort(function (a, b) { return a - b; });
    if (style === 'ieee') {
      // IEEE separates non-contiguous brackets: [1], [3]; contiguous 3+ ranges: [1]–[3]
      var runs = [];
      var start = sorted[0];
      var prev = sorted[0];
      for (var i = 1; i < sorted.length; i++) {
        if (sorted[i] === prev + 1) {
          prev = sorted[i];
        } else {
          runs.push([start, prev]);
          start = sorted[i];
          prev = sorted[i];
        }
      }
      runs.push([start, prev]);
      return runs.map(function (r) {
        if (r[0] === r[1]) return '[' + r[0] + ']';
        if (r[1] === r[0] + 1) return '[' + r[0] + '], [' + r[1] + ']';
        return '[' + r[0] + ']\u2013[' + r[1] + ']';
      }).join(', ');
    }
    // GB/T 7714: [1, 3] or [1-3]
    return '[' + sorted.join(', ') + ']';
  }

  function formatInlineCitationGroup(refs, style, options) {
    var list = Array.isArray(refs) ? refs.filter(Boolean) : [];
    if (list.length === 0) return '';
    var st = normalizeStyle(style);
    var opts = options || {};
    var numMap = opts.numberMap || null;

    if (list.length === 1) {
      var singleIdx = (numMap && numMap[list[0].id]) || opts.index || opts.startIndex || 1;
      return formatInlineCitation(list[0], st, { locator: opts.locator, index: singleIdx });
    }

    if (st === 'ieee' || st === 'gbt7714') {
      var nums = list.map(function (r, idx) {
        return (numMap && numMap[r.id]) || (opts.startIndex ? opts.startIndex + idx : idx + 1);
      });
      return formatNumberedGroup(nums, st);
    }

    if (st === 'bluebook') {
      return list.map(function (r) { return formatInlineCore(r, st, ''); }).join('; ');
    }
    return '(' + list.map(function (r) { return formatInlineCore(r, st, ''); }).join('; ') + ')';
  }

  function gbtTypeCode(type) {
    switch (type) {
      case 'article-journal': return '[J]';
      case 'book': return '[M]';
      case 'chapter': return '[M]';
      case 'paper-conference': return '[C]';
      case 'thesis': return '[D]';
      case 'report': return '[R]';
      case 'patent': return '[P]';
      case 'webpage': return '[EB/OL]';
      case 'legal_case':
      case 'legislation': return '[Z]';
      default: return '[Z]';
    }
  }

  function formatBibliographyEntry(ref, style, index) {
    if (!ref) return '';
    var st = normalizeStyle(style);
    var creators = formatCreatorBlock(ref, st);
    var yr = dateDisplay(ref);
    var link = doiOrUrl(ref);
    var isBook = ref.type === 'book' || ref.type === 'report' || ref.type === 'thesis';
    var isChapter = ref.type === 'chapter';

    if (st === 'bluebook') {
      if (ref.type === 'legal_case') {
        return ensurePeriod(formatBluebookCase(ref, '') + (link ? ', ' + link : ''));
      }
      if (ref.type === 'legislation') {
        return ensurePeriod(formatBluebookStatute(ref, '') + (link ? ', ' + link : ''));
      }
      var bbParts = [];
      if (creators) bbParts.push(creators);
      bbParts.push(ref.title);
      var citeTail = [ref.volume, ref.venue, ref.pages].filter(Boolean).join(' ');
      if (citeTail) bbParts.push(citeTail);
      var line = bbParts.join(', ') + (ref.year ? ' (' + ref.year + ')' : '');
      return ensurePeriod(line + (link ? ', ' + link : ''));
    }

    if (st === 'ieee') {
      var prefix = '[' + (typeof index === 'number' && index > 0 ? index : ref.citationKey) + '] ';
      var tail = [];
      if (isBook) {
        if (ref.publisher) tail.push(ref.publisher);
        if (ref.year) tail.push(yr);
      } else if (isChapter) {
        if (ref.venue) tail.push('in ' + ref.venue);
        if (ref.publisher) tail.push(ref.publisher);
        if (ref.pages) tail.push('pp. ' + ref.pages);
        if (ref.year) tail.push(yr);
      } else {
        if (ref.venue) tail.push(ref.venue);
        if (ref.volume) tail.push('vol. ' + ref.volume);
        if (ref.issue) tail.push('no. ' + ref.issue);
        if (ref.pages) tail.push('pp. ' + ref.pages);
        if (ref.year) tail.push(yr);
      }
      if (ref.doi) tail.push('doi: ' + ref.doi);
      else if (ref.url) tail.push(ref.url);

      var ieHead = [];
      if (creators) ieHead.push(creators);
      if (isBook) {
        ieHead.push(ref.title);
      } else {
        ieHead.push(tail.length > 0 ? ('"' + ref.title + ',"') : ('"' + ref.title + '."'));
      }
      var body = ieHead.concat(tail).join(', ').replace(',",', ',"').replace('."', '."');
      return prefix + ensurePeriod(body);
    }

    if (st === 'gbt7714') {
      var gPrefix = typeof index === 'number' && index > 0 ? '[' + index + '] ' : '';
      var gParts = [];
      if (creators) gParts.push(ensurePeriod(creators));
      if (isChapter && ref.venue) {
        var hostEds = ref.editors && ref.editors.length ? formatAuthorList(ref.editors, 'gbt7714') + '. ' : '';
        gParts.push(ref.title + '[M]//' + hostEds + ref.venue + '.');
        var chTail = [ref.publisher, yr].filter(Boolean).join(', ') + (ref.pages ? ': ' + ref.pages : '');
        if (chTail) gParts.push(ensurePeriod(chTail));
      } else {
        gParts.push(ref.title + gbtTypeCode(ref.type) + '.');
        var pubSeg = '';
        if (ref.venue) pubSeg += ref.venue + ', ';
        else if (ref.publisher) pubSeg += ref.publisher + ', ';
        pubSeg += yr;
        if (ref.volume) pubSeg += ', ' + ref.volume;
        if (ref.issue) pubSeg += '(' + ref.issue + ')';
        if (ref.pages) pubSeg += ': ' + ref.pages;
        gParts.push(ensurePeriod(pubSeg));
      }
      if (link) gParts.push(link);
      return gPrefix + gParts.join(' ').replace(/\s+/g, ' ').trim();
    }

    if (st === 'chicago') {
      var cParts = [];
      var cTitle = isBook ? ensurePeriod(ref.title) : ('"' + ensurePeriod(ref.title) + '"');
      if (creators) {
        cParts.push(ensurePeriod(creators));
        cParts.push(ensurePeriod(yr));
        cParts.push(cTitle);
      } else {
        // Authorless works start with title before year
        cParts.push(cTitle);
        cParts.push(ensurePeriod(yr));
      }
      var cVenue = isChapter && ref.venue ? ('In ' + ref.venue) : (ref.venue || ref.publisher || '');
      if (ref.volume) cVenue += (cVenue ? ' ' : '') + ref.volume;
      if (ref.issue) cVenue += ', no. ' + ref.issue;
      if (ref.pages) cVenue += ': ' + ref.pages;
      if (cVenue) cParts.push(ensurePeriod(cVenue));
      if (link) cParts.push(ensurePeriod(link));
      return cParts.join(' ').replace(/\s+/g, ' ').trim();
    }

    // Default: APA 7th
    var aParts = [];
    if (creators) {
      aParts.push(ensurePeriod(creators));
      aParts.push('(' + yr + ').');
      aParts.push(ensurePeriod(ref.title));
    } else {
      // APA 7th: authorless works move title to author position before (year).
      aParts.push(ensurePeriod(ref.title));
      aParts.push('(' + yr + ').');
    }
    var aVenue = isChapter && ref.venue ? ('In ' + ref.venue) : (ref.venue || ref.publisher || '');
    if (ref.volume) {
      aVenue += (aVenue ? ', ' : '') + ref.volume;
      if (ref.issue) aVenue += '(' + ref.issue + ')';
    } else if (ref.issue) {
      aVenue += (aVenue ? ', ' : '') + '(' + ref.issue + ')';
    }
    if (ref.pages) aVenue += (aVenue ? ', ' : '') + (isChapter ? 'pp. ' + ref.pages : ref.pages);
    if (aVenue) aParts.push(ensurePeriod(aVenue));
    if (link) aParts.push(link);
    return aParts.join(' ').replace(/\s+/g, ' ').trim();
  }

  function formatBibliographyList(refs, style, numberMap) {
    var list = Array.isArray(refs) ? refs.filter(Boolean) : [];
    var st = normalizeStyle(style);
    var ordered = list.slice();
    if (st === 'apa' || st === 'chicago') {
      ordered.sort(function (a, b) {
        var ka = (formatCreatorBlock(a, st) || a.title || '').toLowerCase();
        var kb = (formatCreatorBlock(b, st) || b.title || '').toLowerCase();
        if (ka !== kb) return ka < kb ? -1 : 1;
        return (a.year || 0) - (b.year || 0);
      });
    }
    return ordered.map(function (ref, idx) {
      var num = (numberMap && numberMap[ref.id]) || (idx + 1);
      return formatBibliographyEntry(ref, st, num);
    }).join('\n');
  }

  return {
    STYLES: STYLES,
    normalizeStyle: normalizeStyle,
    formatAuthorList: formatAuthorList,
    formatCreatorBlock: formatCreatorBlock,
    formatInlineCitation: formatInlineCitation,
    formatInlineCitationGroup: formatInlineCitationGroup,
    formatBibliographyEntry: formatBibliographyEntry,
    formatBibliographyList: formatBibliographyList
  };
});
