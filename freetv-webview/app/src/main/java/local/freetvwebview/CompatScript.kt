/**
 * Ce fichier fait partie de Free TV, lecteur du direct pour teleiseurs Android anciens.
 * Copyright (C) 2026 esver
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Ce programme est un logiciel libre : vous pouvez le redistribuer et/ou le modifier
 * selon les termes de la licence Publique Generale GNU (version 3 ou, au choix,
 * version posterieure). Le texte integral est dans le fichier LICENSE.
 */
package local.freetvwebview

/**
 * Script de compatibilite materielle.
 *
 * Motif mesure sur cette TV (MediaTek MT5890, Android 7.0, WebView 119) : le decodeur
 * materiel HEVC est bien cree ("create MediaCodec video decoder, mime video/hevc,
 * decoder name OMX.MTK.VIDEO.DECODER.HEVC") mais la negotiation Chromium/OMX echoue
 * ("MTK.DECODER.HEVC.kick component does not support metadata mode; using fallback",
 * "getConfig(...) ERROR: UnsupportedSetting") et aucune image ne sort : la balise video
 * reste a readyState=0, emet "waiting", puis play() echoue et le lecteur OQEE bascule sur
 * sa variante H.264 trop tard (seance DRM deja abimee -> shaka_error_3014).
 *
 * Le script dit donc la verite a la page sur ce que l'appareil sait decoder : HEVC et AV1
 * ne sont pas decodables, seuls H.264 / VP8 / VP9 / AAC le sont. Le manifeste recu contient
 * egalement des representations H.264 : en les lui presenting seules, le lecteur les choisit
 * des le depart au lieu d'essayer HEVC.
 *
 * Ce qui n'est PAS touche : authentification, serveurs de licence, ContentProtection des
 * pistes conservees. Les licences restent demandees et delivrees par Free, et le
 * dechiffrement reste fait par le CDM Widevine de l'appareil.
 */
object CompatScript {

    /** Codages que cet appareil ne sait pas decoder (mesure, pas une supposition). */
    private val BLOCKED_TOKENS = listOf("hvc1", "hev1", "h265", "hevc", "x-h265", "av01")

    /** Mentir sur isTypeSupported / canPlayType : le lecteur ne doit pas proposer HEVC/AV1. */
    private const val BLOCK_CODECS = true

    /**
     * Filtrer les manifestes DASH (.mpd) cotes client : ne presenter que les pistes
     * decodables. C'est le levier qui manque a isTypeSupported seul : OQEE/Shaka appelle
     * quand meme addSourceBuffer('hvc1...').
     */
    private const val FILTER_MPD = true

    /** Faire echouer addSourceBuffer sur les codages bloques (test de repli, optionnel). */
    private const val THROW_ON_SOURCE_BUFFER = false

    private const val JS = """
(function () {
  var TAG = '[compat] ';
  function log(m) { try { console.log(TAG + m); } catch (e) {} }

  var BLOCKED = __BLOCKED__;
  var BLOCK_CODECS = __BLOCK_CODECS__;
  var FILTER_MPD = __FILTER_MPD__;
  var THROW_SB = __THROW_SB__;

  function isBlocked(value) {
    if (!value) { return false; }
    var v = String(value).toLowerCase();
    for (var i = 0; i < BLOCKED.length; i++) {
      if (v.indexOf(BLOCKED[i]) >= 0) { return true; }
    }
    return false;
  }

  var stats = { blockedIsTypeSupported: 0, blockedCanPlayType: 0, blockedSourceBuffer: 0,
                removedRepresentations: 0, removedAdaptationSets: 0, manifestsSeen: 0 };
  try { window.__oqeeCompat = stats; } catch (e) {}

  if (BLOCK_CODECS && typeof window.MediaSource === 'function') {
    var its = MediaSource.isTypeSupported;
    MediaSource.isTypeSupported = function (codec) {
      if (isBlocked(codec)) {
        stats.blockedIsTypeSupported++;
        log('MediaSource.isTypeSupported(' + codec + ') -> false : decodage non supporte par cet appareil');
        return false;
      }
      return its.call(MediaSource, codec);
    };
  }

  if (BLOCK_CODECS) {
    var cpt = HTMLMediaElement.prototype.canPlayType;
    HTMLMediaElement.prototype.canPlayType = function (type) {
      if (isBlocked(type)) {
        stats.blockedCanPlayType++;
        log('canPlayType(' + type + ') -> "" : decodage non supporte par cet appareil');
        return '';
      }
      return cpt.call(this, type);
    };
  }

  if (BLOCK_CODECS && typeof window.MediaSource === 'function' &&
      MediaSource.prototype && MediaSource.prototype.addSourceBuffer) {
    var asb = MediaSource.prototype.addSourceBuffer;
    MediaSource.prototype.addSourceBuffer = function (codec) {
      if (isBlocked(codec)) {
        stats.blockedSourceBuffer++;
        log('addSourceBuffer(' + codec + ') refuse : decodage non supporte par cet appareil');
        if (THROW_SB) {
          var err = new DOMException('decodage ' + codec + ' non supporte par cet appareil',
                                     'NotSupportedError');
          throw err;
        }
      }
      return asb.call(this, codec);
    };
  }

  function copyHeaders(headers) {
    var out = [];
    try {
      headers.forEach(function (value, key) {
        if (key.toLowerCase() !== 'content-length') { out.push([key, value]); }
      });
    } catch (e) {}
    return out;
  }

  function describeVideoTracks(doc) {
    var seen = [];
    try {
      var reps = doc.getElementsByTagName('Representation');
      for (var i = 0; i < reps.length; i++) {
        var parent = reps[i].parentNode;
        var mime = (parent && parent.getAttribute &&
                    (parent.getAttribute('mimeType') || parent.getAttribute('contentType'))) || '';
        var own = reps[i].getAttribute('mimeType') || '';
        if (mime.indexOf('video') < 0 && own.indexOf('video') < 0) { continue; }
        seen.push((reps[i].getAttribute('codecs') || '?') + ' ' +
                  (reps[i].getAttribute('width') || '?') + 'x' +
                  (reps[i].getAttribute('height') || '?') + ' @' +
                  (reps[i].getAttribute('bandwidth') || '?'));
      }
    } catch (e) {}
    return seen;
  }

  function describeDrm(doc) {
    var out = [];
    var seen = {};
    var cps = doc.getElementsByTagName('ContentProtection');
    for (var i = 0; i < cps.length; i++) {
      var cp = cps[i];
      var scheme = cp.getAttribute('schemeIdUri') || '';
      var value = cp.getAttribute('value') || '';
      var kid = cp.getAttribute('cenc:default_KID') || cp.getAttribute('default_KID') || '';
      var pssh = '';
      for (var j = 0; j < cp.childNodes.length; j++) {
        var n = cp.childNodes[j];
        if (String(n.nodeName).toLowerCase() === 'pssh') {
          pssh = String(n.textContent || '').replace(/\s+/g, '');
          break;
        }
      }
      var line = 'scheme=' + scheme + ' value=' + value + ' kid=' + kid +
                 ' pssh=' + (pssh ? pssh.substring(0, 24) + '...(' + pssh.length + ' b64)' : 'none');
      if (!seen[line]) { seen[line] = true; out.push(line); }
    }
    return out;
  }

  function describeSegments(doc) {
    var out = [];
    var sts = doc.getElementsByTagName('SegmentTemplate');
    for (var i = 0; i < sts.length && out.length < 6; i++) {
      out.push('init=' + (sts[i].getAttribute('initialization') || '') +
               ' media=' + (sts[i].getAttribute('media') || '') +
               ' timescale=' + (sts[i].getAttribute('timescale') || '') +
               ' startNumber=' + (sts[i].getAttribute('startNumber') || ''));
    }
    var timelines = doc.getElementsByTagName('SegmentTimeline');
    out.push('SegmentTimeline=' + timelines.length);
    return out;
  }

  function dumpManifest(text, url) {
    var chunk = 1200;
    var n = 0;
    for (var i = 0; i < text.length; i += chunk) {
      log('mpd#' + (n++) + ' ' + text.substring(i, i + chunk));
      if (n >= 14) { log('mpd#... tronque (' + text.length + ' octets, ' + url + ')'); break; }
    }
  }

  function collectKids(doc) {
    var out = [];
    try {
      var cps = doc.getElementsByTagName('ContentProtection');
      for (var i = 0; i < cps.length; i++) {
        var kid = cps[i].getAttribute('cenc:default_KID') || cps[i].getAttribute('default_KID') || '';
        if (kid && out.indexOf(kid) < 0) { out.push(kid); }
      }
      if (out.length) { window.__oqeeKids = out; }
    } catch (e) {}
    return out;
  }

  var factsDumped = {};
  function dumpFacts(doc, url) {
    if (factsDumped[url]) { return; }
    factsDumped[url] = true;
    var kids = collectKids(doc);
    if (kids.length) { log('kids widevine du manifeste : ' + kids.join(', ')); }
    var drm = describeDrm(doc);
    for (var i = 0; i < drm.length; i++) { log('drm[' + i + '] ' + drm[i]); }
    log('segments ' + describeSegments(doc).join(' | '));
    log('dur=' + (doc.documentElement.getAttribute('type') || '') + ' ' +
        (doc.documentElement.getAttribute('mediaPresentationDuration') || '') +
        ' minBuffer=' + (doc.documentElement.getAttribute('minBufferTime') || ''));
  }

  function filterMpd(text, url) {
    var doc;
    try {
      doc = new DOMParser().parseFromString(text, 'application/xml');
    } catch (e) {
      log('manifeste non analysable : ' + e);
      return null;
    }
    if (!doc || !doc.documentElement || String(doc.documentElement.nodeName).indexOf('MPD') < 0) {
      log('manifeste ignore (racine=' + (doc && doc.documentElement ? doc.documentElement.nodeName : '?') + ') ' + url);
      return null;
    }
    stats.manifestsSeen++;
    log('manifeste avant filtre : ' + describeVideoTracks(doc).join(' | '));

    var reps = Array.prototype.slice.call(doc.getElementsByTagName('Representation'));
    for (var i = 0; i < reps.length; i++) {
      var codecs = reps[i].getAttribute('codecs') || '';
      if (isBlocked(codecs)) {
        try {
          reps[i].parentNode.removeChild(reps[i]);
          stats.removedRepresentations++;
          log('Representation retiree du manifeste : ' + codecs);
        } catch (e) { log('retrait Representation impossible : ' + e); }
      }
    }

    var sets = Array.prototype.slice.call(doc.getElementsByTagName('AdaptationSet'));
    for (var j = 0; j < sets.length; j++) {
      var set = sets[j];
      if (!set.parentNode) { continue; }
      var setCodecs = set.getAttribute('codecs') || '';
      var setMime = set.getAttribute('mimeType') || set.getAttribute('contentType') || '';
      if (isBlocked(setCodecs)) {
        set.parentNode.removeChild(set);
        stats.removedAdaptationSets++;
        log('AdaptationSet retire du manifeste : ' + setCodecs);
        continue;
      }
      if (setMime.indexOf('video') >= 0 && set.getElementsByTagName('Representation').length === 0) {
        set.parentNode.removeChild(set);
        stats.removedAdaptationSets++;
        log('AdaptationSet video sans representation retire');
      }
    }

    if (!stats.removedRepresentations && !stats.removedAdaptationSets) {
      log('manifeste sans contenu bloque, laisse tel quel : ' + url);
      dumpFacts(doc, url);
      return null;
    }
    var out;
    try { out = new XMLSerializer().serializeToString(doc); } catch (e) { log('serialisation echoee : ' + e); return null; }
    log('manifeste apres filtre (' + stats.removedRepresentations + ' Representation, ' +
        stats.removedAdaptationSets + ' AdaptationSet retirees) : ' + describeVideoTracks(doc).join(' | '));
    dumpFacts(doc, url);
    return out;
  }

  if (FILTER_MPD) {
    var of = window.fetch;
    try { window.__oqeeRawFetch = of; } catch (e) {}
    if (of) {
      window.fetch = function (input, init) {
        var url = (typeof input === 'string') ? input : ((input && input.url) || String(input));
        var p = of.apply(this, arguments);
        if (url.indexOf('.mpd') < 0) { return p; }
        return p.then(function (res) {
          return res.text().then(function (body) {
            if (!factsDumped[url]) { dumpManifest(body, url); }
            var filtered = filterMpd(body, url);
            var payload = filtered === null ? body : filtered;
            return new Response(payload, {
              status: res.status, statusText: res.statusText, headers: copyHeaders(res.headers)
            });
          }, function (e) {
            log('lecture du manifeste echoee : ' + (e && e.message));
            return res;
          });
        });
      };
    } else {
      log('fetch indisponible : filtre manifeste non applique');
    }
  }

  log('compat appliquee : codecs bloques ' + BLOCKED.join(', ') +
      ' | isTypeSupported=' + BLOCK_CODECS + ' | filtre manifeste=' + FILTER_MPD +
      ' | addSourceBuffer strict=' + THROW_SB);
})();
"""

    fun js(): String {
        val list = BLOCKED_TOKENS.joinToString(", ") { "\"$it\"" }
        return JS
            .replace("__BLOCKED__", "[$list]")
            .replace("__BLOCK_CODECS__", BLOCK_CODECS.toString())
            .replace("__FILTER_MPD__", FILTER_MPD.toString())
            .replace("__THROW_SB__", THROW_ON_SOURCE_BUFFER.toString())
    }
}
