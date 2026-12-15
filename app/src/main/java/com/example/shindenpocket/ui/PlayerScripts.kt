package com.example.shindenpocket.ui

import com.example.shindenpocket.data.EpisodeSource
import java.util.Locale

/**
 * Skrypt neutralizujący komunikaty wykrywania blokady reklam oraz blokujący wyskakujące okna (pop-up),
 * bez fałszowania odsłon i bez udawania pomyślnego załadowania bibliotek reklamowych.
 */
internal val antiAdblockScript: String = """
(function () {
  try {
    if (window.__pocketAB) return;
    window.__pocketAB = true;

    try {
      window.open = function () { return null; };
    } catch (e) {}

    function defineFlag(name, value) {
      try {
        Object.defineProperty(window, name, {
          configurable: true,
          enumerable: true,
          get: function () { return value; },
          set: function () {}
        });
      } catch (e) {
        try { window[name] = value; } catch (_) {}
      }
    }

    defineFlag('canRunAds', true);
    defineFlag('isAdBlockActive', false);
    defineFlag('adblock', false);
    defineFlag('adBlockDetected', false);
    defineFlag('hasAdblock', false);

    var host = (window.location && window.location.hostname || '').toLowerCase();
    if (host === 'shinden.pl' || host.endsWith('.shinden.pl')) {
      var WARN_STYLE_ID = 'shinden-pocket-ab-notice-style';
      var WARN_CSS = [
        '.adblock-info, .adblock-notice, .adblock-warning, .adblock-modal, #adblock-modal, #adb-notice {',
        '  display: none !important; visibility: hidden !important; pointer-events: none !important;',
        '}'
      ].join('\n');

      function injectNoticeFilter() {
        var root = document.head || document.documentElement;
        if (!root || document.getElementById(WARN_STYLE_ID)) return;
        var style = document.createElement('style');
        style.id = WARN_STYLE_ID;
        style.textContent = WARN_CSS;
        root.appendChild(style);
      }

      if (document.documentElement) {
        injectNoticeFilter();
      } else {
        document.addEventListener('DOMContentLoaded', injectNoticeFilter, { once: true });
      }
    }
  } catch (e) {}
})();
""".trimIndent()

/**
 * Wybór źródła na stronie odcinka Shindena.
 *
 * Zachowany dla zgodności dotychczasowych wywołań i testów: `index` jest ignorowany,
 * bo kolejność na liście nigdy nie jest dowodem tożsamości źródła.
 */
internal fun playerSelectionScript(
    source: EpisodeSource,
    @Suppress("UNUSED_PARAMETER") index: Int
): String = playbackSourceSelectionScript(source)

/** Klucz źródła współdzielony przez skrypt wyboru i sondę stanu (bez mostu JS). */
internal fun playbackSourceKey(source: EpisodeSource): String =
    source.playerId.orEmpty() + "|" +
        source.service.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ") + "|" +
        source.quality.orEmpty() + "|" +
        source.languages.joinToString(",")

/**
 * Match one row by online_id or, without an ID on the candidate, exact metadata.
 * Dispatching a click does not prove that the player is ready.
 */
internal fun playbackSourceSelectionScript(source: EpisodeSource): String {
    val id = quoteJsString(source.playerId.orEmpty())
    val label = quoteJsString(source.service)
    val qualityKey = quoteJsString(source.quality.orEmpty())
    val languagesKey = quoteJsString(source.languages.joinToString(","))
    val languages = source.languages.joinToString(",", "[", "]") { quoteJsString(it) }
    return """
(function () {
  var onlineId = $id;
  var service = $label.toLowerCase().replace(/\s+/g, ' ').trim();
  var quality = $qualityKey.toLowerCase().replace(/\s+/g, ' ').trim();
  var languages = $languages;
  var selectionKey = onlineId + '|' + service + '|' + $qualityKey + '|' + $languagesKey;

  // Okno "Oglądasz bez konta" jest zamykane na cały dzień po ustawieniu klucza
  // w localStorage (data w strefie Europe/Warsaw). Nie wpływa to na uprawnienia.
  try {
    var warsawDay = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Europe/Warsaw' }).format(new Date());
    localStorage.setItem('sh.gosc.okno', warsawDay);
  } catch (e) {}

  var rowCount = 0;
  function publish(clicked, matchedBy, ambiguous) {
    window.__ppSelection = {
      key: selectionKey,
      rowCount: rowCount,
      clicked: !!clicked,
      matchedBy: matchedBy || '',
      ambiguous: !!ambiguous,
      onlineId: onlineId,
      service: service,
      at: Date.now()
    };
    return window.__ppSelection;
  }

  function currentResult() {
    return JSON.stringify(window.__ppSelection || {});
  }

  if (window.__ppSelection && window.__ppSelection.key === selectionKey &&
      window.__ppSelection.clicked) return currentResult();

  publish(false, '', false);
  if (window.__shindenPocketSelectTimer) {
    clearInterval(window.__shindenPocketSelectTimer);
    window.__shindenPocketSelectTimer = null;
  }

  function normalize(value) {
    return String(value == null ? '' : value).toLowerCase().replace(/\s+/g, ' ').trim();
  }

  function parseOnlineId(raw) {
    raw = (raw || '').trim();
    if (!raw) return '';
    if (/^[0-9]+$/.test(raw)) return raw;
    try {
      var value = JSON.parse(raw);
      var id = value && value.online_id != null ? String(value.online_id).trim() : '';
      return /^[0-9]+$/.test(id) ? id : '';
    } catch (e) {
      return '';
    }
  }

  function isSuggestedRow(row) {
    return row.id === 'episode-suggested-row' ||
      row.hasAttribute('data-sug') ||
      !!(row.closest && row.closest('#episode-suggested-row')) ||
      !!row.querySelector('[data-sug]');
  }

  function collectRows() {
    var selectors = [
      '.ep-players li',
      '[data-sh-module="episode-players"] li',
      '.ep-pl-list > li',
      '.ep-pl-list .ep-pl-row',
      '.ep-pl-row'
    ];
    var rows = [];
    for (var s = 0; s < selectors.length; s++) {
      var nodes = document.querySelectorAll(selectors[s]);
      for (var n = 0; n < nodes.length; n++) {
        var row = nodes[n];
        if (rows.indexOf(row) !== -1 || isSuggestedRow(row)) continue;
        // Keep the LI (React key) and its single inner row as one candidate.
        if (row.tagName === 'LI' && (row.querySelectorAll('.ep-pl-row').length > 1 ||
            row.querySelector('#episode-suggested-row'))) continue;
        if (rows.some(function (outer) { return outer.contains(row); })) continue;
        var hasButton = !!row.querySelector('.change-video-player, button, [role="button"], a.ep-pl-row__host');
        if (!hasButton && !row.matches('.ep-pl-row, [role="button"]') && !row.querySelector('.ep-pl-row')) continue;
        rows.push(row);
      }
    }
    var legacy = document.querySelectorAll('table .change-video-player');
    for (var k = 0; k < legacy.length; k++) {
      var legacyRow = legacy[k].closest('tr');
      if (legacyRow && rows.indexOf(legacyRow) === -1 && !isSuggestedRow(legacyRow)) rows.push(legacyRow);
    }
    return rows;
  }

  function clickRow(row) {
    var selectors = [
      '.change-video-player, .ep-pl-row__play, button[data-episode], [role="button"][data-online-id]',
      'button, [role="button"]',
      'a.ep-pl-row__host',
      '.ep-pl-row'
    ];
    for (var i = 0; i < selectors.length; i++) {
      var actions = Array.from(row.querySelectorAll(selectors[i])).filter(function (el) {
        return !el.closest('a[href*="/report-player/"], [data-report], .ep-pl-row__report, [aria-haspopup]') &&
          (!el.matches('button') || !el.querySelector('a[href*="/report-player/"]'));
      });
      if (row.matches(selectors[i]) && !actions.length) actions.push(row);
      if (!actions.length) continue;
      if (actions.length !== 1) { publish(false, '', true); return false; }
      if (actions[0].matches(':disabled, [aria-disabled="true"]')) return false;
      actions[0].click();
      return true;
    }
    return false;
  }

  // A numeric list index is not necessarily an online_id. Check the episode's
  // own catalog when available, even if a cached source has the same number.
  function catalogMatches() {
    var data = document.getElementById('episode-players-data');
    if (!data) return true;
    try {
      var players = JSON.parse(data.textContent).players;
      var matches = players.filter(function (p) { return String(p.online_id) === onlineId; });
      return matches.length === 1 && normalize(matches[0].player) === service;
    } catch (e) { return false; }
  }

  function rowIds(row, methods) {
    var ids = [];
    function add(id, method) {
      if (!id || ids.indexOf(id) !== -1) return;
      ids.push(id);
      if (methods) methods.push(method);
    }
    [row].concat(Array.from(row.querySelectorAll('[data-online-id], [data-episode]'))).forEach(function (el) {
      add(parseOnlineId(el.getAttribute('data-online-id')), 'data-online-id');
      add(parseOnlineId(el.getAttribute('data-episode')), 'data-episode');
    });
    row.querySelectorAll('a[href*="/report-player/"]').forEach(function (link) {
      var match = link.pathname.match(/\/report-player\/([0-9]+)\/?$/);
      if (match && link.origin === location.origin) add(match[1], 'report-player');
    });
    // Generic IDs and React keys are only candidates on the source row itself.
    [row].concat(Array.from(row.querySelectorAll('.ep-pl-row'))).forEach(function (el) {
      add(parseOnlineId(el.getAttribute('data-id')), 'data-id');
      var key = Object.keys(el).find(function (name) {
        return /^__react(Fiber|InternalInstance)\${'$'}/.test(name);
      });
      var fiber = key && el[key];
      for (var depth = 0; fiber && depth < 3; depth++, fiber = fiber.return) {
        if (/^[0-9]+$/.test(String(fiber.key))) { add(String(fiber.key), 'react-key'); break; }
      }
    });
    return ids;
  }

  function tableCell(row, names) {
    if (row.tagName !== 'TR') return null;
    var table = row.closest('table');
    var header = table && table.querySelector('th');
    var headers = header && header.closest('tr');
    if (!headers) return null;
    for (var i = 0; i < headers.cells.length; i++) {
      if (names.indexOf(normalize(headers.cells[i].textContent)) !== -1) return row.cells[i];
    }
    return null;
  }

  // Etykieta hosta to wyłącznie dedykowany element wiersza, nie dowolny tekst wiersza.
  function hostLabelOf(row) {
    var host = row.querySelector('.ep-pl-row__host') || tableCell(row, ['serwis', 'hosting', 'player', 'odtwarzacz']);
    return host ? normalize(host.textContent) : '';
  }

  function qualityLabelOf(row) {
    var cell = row.querySelector('[data-quality], .ep-pl-row__quality, .ep-pl-row__res') ||
      tableCell(row, ['jakość', 'rozdzielczość']);
    return cell ? normalize(cell.getAttribute('data-quality') || cell.textContent) : '';
  }

  function languageLabelsOf(row) {
    var nodes = row.querySelectorAll(
      '[data-language], [data-lang], [class*="flag-icon"], img[class*="flag"]'
    );
    var labels = [];
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var label = normalize(
        el.getAttribute('title') || el.getAttribute('data-original-title') ||
        el.getAttribute('aria-label') || el.getAttribute('alt') ||
        el.getAttribute('data-language') || el.getAttribute('data-lang')
      );
      if (label && labels.indexOf(label) === -1) labels.push(label);
    }
    return labels;
  }

  // Wszystkie podane metadane muszą pasować dokładnie; brak etykiety to brak dowodu.
  function qualityMatches(label) {
    return label.replace(/^(\d{3,4})p$/, '${'$'}1') === quality.replace(/^(\d{3,4})p$/, '${'$'}1');
  }

  function metadataMatches(row) {
    if (!service || hostLabelOf(row) !== service) return false;
    if (quality && !qualityMatches(qualityLabelOf(row))) return false;
    if (languages.length) {
      var labels = languageLabelsOf(row);
      if (!labels.length) return false;
      for (var i = 0; i < languages.length; i++) {
        var wanted = normalize(languages[i]);
        if (wanted && labels.indexOf(wanted) === -1) return false;
      }
    }
    return true;
  }

  function selectInList(rows) {
    if (onlineId) {
      var exact = rows.filter(function (row) { return rowIds(row).indexOf(onlineId) !== -1; });
      if (exact.length > 1 || (exact.length === 1 && rowIds(exact[0]).length !== 1)) {
        publish(false, '', true);
        return null;
      }
      if (exact.length === 1) {
        var methods = [];
        rowIds(exact[0], methods);
        var host = hostLabelOf(exact[0]);
        var res = qualityLabelOf(exact[0]);
        if ((methods[0] === 'react-key' || methods[0] === 'data-id') &&
            (!catalogMatches() || (host && host !== service) || (res && quality && !qualityMatches(res)))) {
          publish(false, '', true);
          return null;
        }
        return { row: exact[0], matchedBy: methods[0] };
      }
    }
    var matched = rows.filter(metadataMatches);
    if (matched.length > 1) { publish(false, '', true); return null; }
    if (matched.length) {
      var ids = rowIds(matched[0]);
      if (ids.length > 1) { publish(false, '', true); return null; }
      if (onlineId && ids.length) return null;
    }
    return matched.length === 1 ? { row: matched[0], matchedBy: 'metadata' } : null;
  }

  function markSelected(matchedBy) {
    publish(true, matchedBy, false);
    window.__shindenPocketSelectedKey = selectionKey;
  }

  function attempt() {
    var playerRows = collectRows();
    rowCount = playerRows.length;
    if (playerRows.length > 0) {
      var target = selectInList(playerRows);
      if (target && clickRow(target.row)) {
        markSelected(target.matchedBy);
        return true;
      }
      if (window.__ppSelection && window.__ppSelection.ambiguous) return false;
    }

    publish(false, '', false);
    return false;
  }

  function stopTimer() {
    if (window.__shindenPocketSelectTimer) {
      clearInterval(window.__shindenPocketSelectTimer);
      window.__shindenPocketSelectTimer = null;
    }
  }

  if (attempt()) return currentResult();
  if (window.__ppSelection && window.__ppSelection.ambiguous) return currentResult();

  var tries = 0;
  window.__shindenPocketSelectTimer = setInterval(function () {
    var ambiguous = window.__ppSelection && window.__ppSelection.ambiguous;
    if (ambiguous || attempt() || ++tries >= 14) stopTimer();
  }, 750);
  return currentResult();
})();
""".trimIndent()
}

/**
 * Skrypt odpowiadający za:
 * 1) ukrywanie kontenerów reklamowych na stronie Shindena,
 * 2) tryb kompaktowy ("tylko odtwarzacz"), wycinający wszystko poza aktywnym iframe/video
 *    przy minimalnej liczbie operacji DOM i filtrowanym `MutationObserver`.
 */
internal fun pocketScript(compact: Boolean): String = """
(function () {
  var W = window;
  W.__pocketCompact = $compact;

  if (!W.__pocketInit) {
    W.__pocketInit = true;
    W.__pocketTarget = null;
    W.__pocketAppliedCompact = null;

    try { W.open = function () { return null; }; } catch (e) {}

    var STYLE_ID = 'shinden-pocket-player-style';
    var CSS = [
      'ins.adsbygoogle, .adsbygoogle, [id^="google_ads"], [id^="div-gpt-ad"],' +
      ' iframe[src*="doubleclick"], iframe[src*="googlesyndication"], iframe[src*="adsterra"],' +
      ' iframe[src*="exoclick"], iframe[src*="propeller"]' +
      ' { display: none !important; }',
      'html.pp, html.pp body { margin: 0 !important; padding: 0 !important; background: #000 !important;' +
      ' overflow: hidden !important; width: 100% !important; height: 100% !important; }',
      'html.pp-wait { background: #000 !important; }',
      'html.pp-wait body { opacity: 0 !important; pointer-events: none !important; }',
      'html.pp body { visibility: hidden !important; }',
      '.pp-hide { display: none !important; }',
      '.pp-path { position: relative !important; width: 100% !important; height: 100% !important;' +
      ' min-height: 0 !important; max-width: none !important; margin: 0 !important; padding: 0 !important;' +
      ' border: 0 !important; transform: none !important; filter: none !important;' +
      ' overflow: hidden !important; background: #000 !important; }',
      '.pp-player { position: fixed !important; left: 0 !important; top: 0 !important;' +
      // Android WebView can resolve 100vh to zero even with a visible viewport.
      ' width: 100vw !important; height: 100% !important; max-width: none !important;' +
      ' min-height: 0 !important; margin: 0 !important; padding: 0 !important; border: 0 !important;' +
      ' z-index: 2147483000 !important; background: #000 !important; visibility: visible !important; }'
    ].join('\n');

    var markedNodes = [];

    function markClass(el, className) {
      if (!el || !el.classList) return;
      if (!el.classList.contains(className)) {
        el.classList.add(className);
      }
      if (!el.__ppTracked) {
        el.__ppTracked = true;
        markedNodes.push(el);
      }
    }

    function ensureStyle() {
      if (document.getElementById(STYLE_ID)) return;
      var root = document.head || document.documentElement;
      if (!root) return;
      var s = document.createElement('style');
      s.id = STYLE_ID;
      s.textContent = CSS;
      root.appendChild(s);
    }

    function clearMarks() {
      for (var i = 0; i < markedNodes.length; i++) {
        var node = markedNodes[i];
        if (node && node.classList) {
          node.classList.remove('pp-hide', 'pp-path', 'pp-player');
        }
        if (node) {
          node.__ppTracked = false;
        }
      }
      markedNodes.length = 0;
      if (document.documentElement) {
        document.documentElement.classList.remove('pp', 'pp-wait');
      }
    }

    var IGNORED_SRC = /(doubleclick|googlesyndication|googleadservices|adsterra|exoclick|propeller|popads|criteo|taboola|outbrain|facebook\.com|disqus\.com|recaptcha|reklama\.shinden|adpeeps|spolecznosci|challenges\.cloudflare|turnstile|jenonaw|velocecdn|visariomedia|gmyyuqkubaycjc|dxuyhdxnr|llvpn)/i;

    function isProtectedElement(el) {
      if (!el || el.nodeType !== 1) return false;
      if (el.id === 'ep-komunikat' || el.id === 'sh-turnstile') return true;
      if (el.classList && (
        el.classList.contains('takie-tam') ||
        el.classList.contains('change-video-player')
      )) {
        return true;
      }
      return !!(el.querySelector && el.querySelector('.change-video-player, .takie-tam'));
    }

    function isAdContainer(el) {
      return !!(el && el.closest && el.closest(
        '#sh-turnstile, .ep-ad-center, .takie-tam, .ads, #ad-player, #ad_tmpl, #ad_tmpl2, .spolecznoscinet'
      ));
    }

    function isValidMediaCandidate(el) {
      if (!el || el.nodeType !== 1) return false;
      if (isAdContainer(el)) return false;
      var tag = el.tagName;
      if (tag === 'IFRAME') {
        var src = (el.getAttribute('src') || el.src || '').trim();
        if (src && IGNORED_SRC.test(src)) return false;
        if (!src || !/^https:/i.test(el.src) || src === 'about:blank') {
          return false;
        }
      } else if (tag !== 'VIDEO') {
        return false;
      }
      return true;
    }

    function findContainer() {
      return document.querySelector('#player-block, .ep-online-player, #player-container, .player-container');
    }

    var lastScan = 0, cachedPlayer = null;
    function findPlayer(force) {
      var now = Date.now();
      if (!force && now - lastScan < 900 && (!cachedPlayer || cachedPlayer.isConnected)) {
        return cachedPlayer;
      }
      lastScan = now;
      cachedPlayer = scanPlayer();
      return cachedPlayer;
    }

    function scanPlayer() {
      var dedicatedContainers = [
        document.getElementById('player-block'),
        document.querySelector('.ep-online-player'),
        document.getElementById('player-container'),
        document.querySelector('.player-container')
      ];

      for (var c = 0; c < dedicatedContainers.length; c++) {
        var container = dedicatedContainers[c];
        if (!container) continue;
        var candidates = container.querySelectorAll('iframe, video');
        var bestInContainer = null;
        var bestContainerArea = 0;
        for (var i = 0; i < candidates.length; i++) {
          var cand = candidates[i];
          if (!isValidMediaCandidate(cand)) continue;
          var rect = cand.getBoundingClientRect();
          var area = rect.width * rect.height;
          if (rect.width >= 160 && rect.height >= 90 && area > bestContainerArea) {
            bestInContainer = cand;
            bestContainerArea = area;
          } else if (!bestInContainer) {
            var src = (cand.getAttribute('src') || '').trim();
            if (cand.tagName === 'VIDEO' || (src && src !== 'about:blank')) {
              bestInContainer = cand;
            }
          }
        }
        if (bestInContainer) return bestInContainer;
      }

      var allMedia = document.querySelectorAll('iframe, video');
      var best = null;
      var bestArea = 0;
      for (var j = 0; j < allMedia.length; j++) {
        var el = allMedia[j];
        if (!isValidMediaCandidate(el)) continue;
        var r = el.getBoundingClientRect();
        if (r.width < 200 || r.height < 100) continue;
        var a = r.width * r.height;
        if (a > bestArea) {
          best = el;
          bestArea = a;
        }
      }
      return best;
    }

    // Współdzielone z sondą stanu odtwarzacza (PlaybackWebView) bez mostu JS.
    W.__pocketFindPlayer = findPlayer;

    W.__pocketApply = function (forceReapply) {
      ensureStyle();
      var root = document.documentElement;
      if (!root) return;

      if (!W.__pocketCompact) {
        root.classList.remove('pp-wait');
        if (W.__pocketAppliedCompact !== false || markedNodes.length > 0) {
          clearMarks();
          W.__pocketAppliedCompact = false;
        }
        W.__pocketTarget = null;
        return;
      }

      var target = findPlayer(forceReapply);
      if (!target) {
        if (W.__pocketTarget || markedNodes.length > 0) {
          clearMarks();
          W.__pocketTarget = null;
        }
        root.classList.add('pp-wait');
        W.__pocketAppliedCompact = true;
        return;
      }

      if (
        !forceReapply &&
        W.__pocketAppliedCompact === true &&
        W.__pocketTarget === target &&
        target.isConnected &&
        target.classList.contains('pp-player')
      ) {
        root.classList.remove('pp-wait');
        return;
      }

      clearMarks();
      root.classList.add('pp');
      root.classList.remove('pp-wait');

      W.__pocketTarget = target;

      for (var el = target; el && el !== root; el = el.parentElement) {
        if (el !== target) {
          markClass(el, 'pp-path');
        }
        var parent = el.parentElement;
        if (parent) {
          var children = parent.children;
          for (var k = 0; k < children.length; k++) {
            var sib = children[k];
            var t = sib.tagName;
            if (sib !== el && t !== 'SCRIPT' && t !== 'STYLE' && t !== 'LINK' && t !== 'HEAD' &&
                !isProtectedElement(sib)) {
              markClass(sib, 'pp-hide');
            }
          }
        }
      }
      markClass(target, 'pp-player');
      W.__pocketAppliedCompact = true;
    };

    function isRelevantNode(node) {
      if (!node || node.nodeType !== 1) return false;
      var tag = node.tagName;
      if (tag === 'STYLE' || tag === 'SCRIPT' || tag === 'LINK') return false;
      if (tag === 'IFRAME' || tag === 'VIDEO') return true;
      if (node.id === 'player-block' || node.classList && (
        node.classList.contains('ep-online-player') ||
        node.classList.contains('player-container') ||
        node.classList.contains('ep-players')
      )) {
        return true;
      }
      return !!(node.querySelector && node.querySelector('iframe, video'));
    }

    function hasRelevantMutation(mutations) {
      if (!W.__pocketCompact) return false;
      var current = W.__pocketTarget;
      if (!current || !current.isConnected) return true;

      for (var i = 0; i < mutations.length; i++) {
        var m = mutations[i];
        if (m.type === 'attributes') return true;
        var added = m.addedNodes;
        for (var a = 0; a < added.length; a++) {
          if (isRelevantNode(added[a])) return true;
        }
        var removed = m.removedNodes;
        for (var r = 0; r < removed.length; r++) {
          if (removed[r] === current || isRelevantNode(removed[r])) return true;
        }
      }
      return false;
    }

    var debounceTimer = null;
    var observer = new MutationObserver(function (mutations) {
      if (debounceTimer) return;
      if (!hasRelevantMutation(mutations)) return;
      debounceTimer = setTimeout(function () {
        debounceTimer = null;
        lastScan = 0;
        watchContainer();
        W.__pocketApply(false);
      }, 100);
    });

    var watchedContainer = null;
    function watchContainer() {
      var container = findContainer() || document.body;
      if (watchedContainer === container) return;
      observer.disconnect();
      watchedContainer = container;
      if (!container) return;
      observer.observe(container, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
      if (container.parentElement && container !== document.body) {
        observer.observe(container.parentElement, { childList: true });
      }
    }
    watchContainer();
    W.__ppCompactStop = function () {
      observer.disconnect();
      if (debounceTimer) clearTimeout(debounceTimer);
    };
  }
  W.__pocketApply(true);
  return !W.__pocketCompact || document.documentElement.matches('.pp, .pp-wait');
})();
""".trimIndent()

/**
 * Instaluje sondę stanu odtwarzacza. Sonda nie korzysta z mostu JS: `PlaybackWebView`
 * odpytuje `window.__ppProbe()` przez `evaluateJavascript` i parsuje wynik w Kotlinie.
 * Rozróżnia gotowość ramki/odtwarzacza od faktycznego odtwarzania wideo (jeśli jest dostępne).
 */
internal val playbackProbeCall: String = "(window.__ppProbe?window.__ppProbe():'')"
internal val playbackCancelSelectionScript = """
    clearInterval(window.__shindenPocketSelectTimer);
    window.__shindenPocketSelectTimer = null;
    window.__ppSelection = null;
""".trimIndent()

internal fun playbackProbeScript(reinstall: Boolean = false): String = """
(function () {
  var W = window;
  if (!$reinstall && W.__ppProbeInit && typeof W.__ppProbe === 'function') return;
  if (W.__ppCleanup) W.__ppCleanup();
  W.__ppProbeInit = true;
  W.__ppKeySeq = W.__ppKeySeq || 0;
  var lastVideo = null, lastMedia = '', lastPosition = 0;

  function stopProbe() {
    if (W.__shindenPocketSelectTimer) {
      clearInterval(W.__shindenPocketSelectTimer);
      W.__shindenPocketSelectTimer = null;
    }
    if (W.__ppCleanup) {
      try { W.__ppCleanup(); } catch (e) {}
      W.__ppCleanup = null;
    }
    W.__ppProbe = null;
    W.__ppProbeInit = false;
  }
  W.__ppProbeStop = stopProbe;

  // Każde nowe przeładowanie elementu docelowego jest dowodem zmiany osadzenia.
  function onLoad(event) {
    var target = event.target;
    if (!target || !target.tagName) return;
    var tag = target.tagName;
    if (tag !== 'IFRAME' && tag !== 'VIDEO') return;
    target.__ppLoads = (target.__ppLoads || 0) + 1;
  }
  document.addEventListener('load', onLoad, true);
  W.__ppCleanup = function () {
    document.removeEventListener('load', onLoad, true);
  };

  W.__ppProbe = function () {
    try {
      var find = W.__pocketFindPlayer;
      var el = (W.__pocketTarget && W.__pocketTarget.isConnected)
        ? W.__pocketTarget
        : (typeof find === 'function' ? find() : null);
      if (el !== W.__ppTargetEl) {
        W.__ppTargetEl = el || null;
        if (el && !el.__ppKey) el.__ppKey = 'pp' + (++W.__ppKeySeq);
      }
      var selection = W.__ppSelection || null;
      var result = {
        hasPlayer: !!el,
        kind: el ? String(el.tagName).toLowerCase() : '',
        targetKey: el ? (el.__ppKey || '') : '',
        targetLoads: el ? (el.__ppLoads || 0) : 0,
        iframeUrl: el && el.tagName === 'IFRAME' ? el.src : '',
        selectionKey: selection ? String(selection.key || '') : '',
        rowCount: selection ? selection.rowCount : 0,
        matchedBy: selection ? selection.matchedBy : '',
        selectionClicked: !!(selection && selection.clicked),
        selectionAmbiguous: !!(selection && selection.ambiguous),
        videoPresent: false,
        videoReadyState: 0,
        videoPaused: true,
        videoEnded: false,
        videoError: 0,
        videoKey: '',
        videoPlaying: false
      };
      // Media wyłącznie z bieżącego elementu docelowego lub jego ramki tej samej origin.
      // Cross-origin iframe pozostaje nieprzezroczysty: brak dowodu, żadnych zamienników.
      var video = null;
      if (el && el.tagName === 'VIDEO') {
        video = el;
      } else if (el && el.tagName === 'IFRAME') {
        try {
          var doc = el.contentDocument;
          if (doc) video = doc.querySelector('video');
        } catch (e) {}
      }
      if (video) {
        result.videoPresent = true;
        result.videoReadyState = video.readyState || 0;
        result.videoPaused = video.paused !== false;
        result.videoEnded = !!video.ended;
        result.videoError = video.error ? (video.error.code || -1) : 0;
        result.videoKey = String(video.currentSrc || video.getAttribute('src') || '');
        var position = video.currentTime;
        result.videoPlaying = lastVideo === video && lastMedia === result.videoKey &&
          position > lastPosition && !video.seeking && !result.videoPaused &&
          !result.videoEnded && result.videoReadyState >= 2;
        lastVideo = video;
        lastMedia = result.videoKey;
        lastPosition = position;
      } else {
        lastVideo = null;
      }
      return JSON.stringify(result);
    } catch (e) {
      return JSON.stringify({ hasPlayer: false, error: String(e) });
    }
  };
})();
""".trimIndent()

/** Zatrzymuje media strony i sprząta sondę/timery JS przed zniszczeniem widoku. */
internal val playbackProbeStopScript: String = """
(function () {
  try {
    if (window.__ppProbeStop) window.__ppProbeStop();
    if (window.__ppCompactStop) window.__ppCompactStop();
  } catch (e) {}
})();
""".trimIndent()

/** Pauzuje media osiągalne z poziomu strony; cross-origin ramki obsługuje wyciszenie widoku. */
internal val playbackPauseMediaScript: String = """
(function () {
  try {
    var nodes = document.querySelectorAll('video, audio');
    for (var i = 0; i < nodes.length; i++) {
      try { nodes[i].pause(); } catch (e) {}
    }
  } catch (e) {}
})();
""".trimIndent()

internal fun quoteJsString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '<', '>', '\u2028', '\u2029' -> {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            }
            else -> if (ch < ' ') {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}
