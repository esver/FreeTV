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
 * Script d'observation injecte avant la page de Free.
 *
 * But pure diagnostic : tracer les decisions du lecteur (Shaka) sur cet appareil,
 * a savoir les codecs demandes, ce que le WebView accepte ou refuse, et l'evenement
 * MediaSource "error" qui correspond a l'erreur Shaka 3014 (MEDIA_SOURCE_OPERATION_FAILED).
 * Ne modifie aucune donnee, ne contourne aucun controle.
 */
object ProbeScript {

    const val JS = """
(function () {
  var TAG = '[probe] ';
  function log() {
    try { console.log(TAG + Array.prototype.join.call(arguments, ' | ')); } catch (e) {}
  }
  function safe(f) { try { f(); } catch (e) { log('hook exception ' + e); } }

  safe(function () { log('userAgent=' + navigator.userAgent); });
  safe(function () {
    log('MediaSource=' + (typeof window.MediaSource) + ' EME=' + (typeof navigator.requestMediaKeySystemAccess));
  });

  safe(function () {
    if (typeof window.MediaSource !== 'function') { log('pas de MediaSource : MSE impossible'); return; }
    var its = MediaSource.isTypeSupported;
    MediaSource.isTypeSupported = function (codec) {
      var r;
      try { r = its.call(MediaSource, codec); } catch (e) { r = 'EXCEPTION ' + e.name; }
      log('isTypeSupported(' + codec + ') = ' + r);
      return r;
    };
    var asb = MediaSource.prototype.addSourceBuffer;
    MediaSource.prototype.addSourceBuffer = function (codec) {
      log('addSourceBuffer(' + codec + ')');
      var sb;
      try {
        sb = asb.call(this, codec);
      } catch (e) {
        log('addSourceBuffer(' + codec + ') EXCEPTION ' + e.name + ': ' + e.message);
        throw e;
      }
      ['error', 'abort', 'updateend', 'updatestart'].forEach(function (type) {
        sb.addEventListener(type, function () {
          log('SourceBuffer(' + codec + ') ' + type + ' readyState=' + sb.readyState +
              ' mode=' + sb.mode + ' buffered=' + (sb.buffered ? sb.buffered.length : '?') +
              ' duration=' + sb.timestampOffset);
        });
      });
      return sb;
    };
    var oael = MediaSource.prototype.addEventListener;
    MediaSource.prototype.addEventListener = function (type, listener, options) {
      if (type === 'error') {
        var wrapped = function (event) {
          log('MediaSource ERROR event name=' + (event && event.name) +
              ' message=' + (event && event.message) + ' readyState=' + this.readyState);
          if (typeof listener === 'function') { listener.call(this, event); }
          else if (listener && listener.handleEvent) { listener.handleEvent(event); }
        };
        return oael.call(this, type, wrapped, options);
      }
      return oael.call(this, type, listener, options);
    };
    var msProtoEnd = MediaSource.prototype.endOfStream;
    if (msProtoEnd) {
      MediaSource.prototype.endOfStream = function () {
        log('endOfStream() readyState=' + this.readyState + ' duration=' + this.duration);
        return msProtoEnd.apply(this, arguments);
      };
    }
  });

  safe(function () {
    if (typeof window.MediaSource !== 'function') { return; }
    var proto = window.MediaSource.prototype;
    ['addSourceBuffer', 'endOfStream'].forEach(function (name) {
      var descriptor = Object.getOwnPropertyDescriptor(proto, name);
      if (!descriptor) { log('pas de propriete ' + name + ' sur MediaSource.prototype (getOwnPropertyDescriptor null)'); }
    });
  });

  // Hook Shaka : enregistrement du player des que l'objet est disponible (bundle charge apres ce script).
  safe(function () {
    var tries = 0;
    var timer = setInterval(function () {
      tries += 1;
      var p = window.shaka && window.shaka.Player;
      if (!p || !p.prototype || !p.prototype.addEventListener) {
        if (tries > 60) { clearInterval(timer); log('shaka.Player introuvable apres 30 s'); }
        return;
      }
      clearInterval(timer);
      var oael = p.prototype.addEventListener;
      p.prototype.addEventListener = function (type, listener, options) {
        if (type === 'error') {
          var wrapped = function (event) {
            var e = event && event.detail ? event.detail : event;
            log('shaka error severity=' + (e && e.severity) + ' code=' + (e && e.code) +
                ' data=' + JSON.stringify(e && e.data));
            if (typeof listener === 'function') { listener.call(this, event); }
            else if (listener && listener.handleEvent) { listener.handleEvent(event); }
          };
          return oael.call(this, type, wrapped, options);
        }
        return oael.call(this, type, listener, options);
      };
      log('shaka.Player hooke');
      if (window.shaka.util && window.shaka.util.Error && window.shaka.util.Error.Factory) {
        var F = window.shaka.util.Error.Factory;
        window.shaka.util.Error.Factory = function (severity, category, code, data) {
          var err = new F(severity, category, code, data);
          log('shaka.util.Error category=' + category + ' code=' + code + ' data=' + JSON.stringify(data));
          return err;
        };
      }
    }, 500);
  });

  safe(function () {
    window.addEventListener('error', function (e) {
      log('window error ' + e.message + ' @ ' + e.filename + ':' + e.lineno);
    }, true);
  });

  // Hook play() : journalise le motif exact de refus (DOMException).
  safe(function () {
    var codes = {1: 'ABORTED', 2: 'NETWORK', 3: 'DECODE', 4: 'SRC_NOT_SUPPORTED'};
    function mediaErr(el) {
      var e = el.error;
      if (!e) { return 'none'; }
      return (codes[e.code] || e.code) + (e.message ? ': ' + e.message : '');
    }
    var op = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function () {
      var self = this;
      var p;
      try { p = op.apply(this, arguments); } catch (e) {
        log('play() throw ' + e.name + ': ' + e.message + ' error=' + mediaErr(self));
        throw e;
      }
      if (p && p.catch) {
        p.catch(function (err) {
          log('play() reject ' + (err && err.name) + ': ' + (err && err.message) +
              ' readyState=' + self.readyState + ' networkState=' + self.networkState +
              ' error=' + mediaErr(self) + ' src=' + String(self.currentSrc || self.src).substring(0, 120));
        });
      }
      return p;
    };

    var oae = HTMLMediaElement.prototype.addEventListener;
    HTMLMediaElement.prototype.addEventListener = function (type, listener, options) {
      if (type === 'error' || type === 'stalled' || type === 'waiting' || type === 'loadstart') {
        var self2 = this;
        var wrapped = function (event) {
          log('media event ' + type + ' error=' + mediaErr(self2) +
              ' readyState=' + self2.readyState + ' networkState=' + self2.networkState);
          if (typeof listener === 'function') { listener.call(this, event); }
          else if (listener && listener.handleEvent) { listener.handleEvent(event); }
        };
        return oae.call(this, type, wrapped, options);
      }
      return oae.call(this, type, listener, options);
    };

    // Etat des elements video tous les 5 s (permet de voir si l'image sort vraiment).
    var ticks = 0;
    setInterval(function () {
      ticks += 1;
      if (ticks > 40) { return; }
      var list = document.querySelectorAll('video');
      for (var i = 0; i < list.length; i++) {
        var v = list[i];
        log('video[' + i + '] readyState=' + v.readyState + ' networkState=' + v.networkState +
            ' paused=' + v.paused + ' currentTime=' + v.currentTime.toFixed(2) +
            ' size=' + v.videoWidth + 'x' + v.videoHeight +
            ' error=' + mediaErr(v) +
            ' buffered=' + (v.buffered ? v.buffered.length : 0) +
            ' src=' + String(v.currentSrc || v.src || '(blob?)').substring(0, 90));
      }
    }, 5000);
  });

  // Hook fetch / XHR : statut HTTP reel des requis API, licence et segments media.
  function plainHeaders(h) {
    var out = {};
    if (typeof h.forEach === 'function') { h.forEach(function (v, k) { out[k] = v; }); }
    else { for (var k in h) { out[k] = h[k]; } }
    return out;
  }

  // Seuls ces en-tetes sont journalises en clair : ce sont des reglages, pas des credentials.
  var PLAIN_HEADERS = { 'content-type': 1, 'accept': 1, 'x-oqee-platform': 1,
    'x-oqee-account-provider': 1, 'x-oqee-customization': 1 };
  function visible(name) { return !!PLAIN_HEADERS[String(name).toLowerCase()]; }

  function describeInit(init) {
    if (!init) { return 'aucun'; }
    var parts = [];
    if (init.credentials) { parts.push('credentials=' + init.credentials); }
    if (init.mode) { parts.push('mode=' + init.mode); }
    if (init.cache) { parts.push('cache=' + init.cache); }
    try {
      var h = init.headers;
      if (h) {
        var names = [];
        if (typeof h.forEach === 'function') {
          h.forEach(function (v, k) { names.push(k + '=' + (visible(k) ? v : '<redige>')); });
        } else {
          for (var k in h) { names.push(k + '=' + (visible(k) ? h[k] : '<redige>')); }
        }
        if (names.length) { parts.push('headers[' + names.join('; ') + ']'); }
      }
    } catch (e) {}
    try {
      var b = init.body;
      if (b) {
        parts.push('body=' + (b.byteLength !== undefined ? b.byteLength + ' octets binaires' : String(b).length + ' car.'));
      }
    } catch (e) {}
    return parts.join(' ') || 'aucun';
  }

  safe(function () {
    var RE = /(media\.stream\.proxad\.net|oqee\.net|free\.fr|proxad)/;
    var short = function (u) { u = String(u || ''); return u.length > 170 ? u.substring(0, 170) + '...' : u; };
    var of = window.fetch;
    if (of) {
      window.fetch = function (input, init) {
        var url = (typeof input === 'string') ? input : (input && input.url) || String(input);
        var method = (init && init.method) || (input && input.method) || 'GET';
        var p = of.apply(this, arguments);
        if (RE.test(url)) {
          log('fetch ' + method + ' ' + short(url) + ' init=' + describeInit(init));
          if (url.indexOf('.mpd') >= 0) {
            try { window.__oqeeManifestUrl = url; } catch (e) {}
          }
          if (url.indexOf('/license/') >= 0) {
            try {
              window.__oqeeLicenseUrl = url;
              var bd = init && init.body;
              window.__oqeeLicenseInit = init;
              window.__oqeeLicenseBodyKind = bd ? ((typeof bd) + ' ' + (bd.length || bd.byteLength || 0) + ' octets') : 'aucun';
              // Le corps est un Uint8Array (JSON en UTF-8) : on ne journalise que la forme, pas le contenu.
              var txt = null;
              if (typeof bd === 'string') { txt = bd; }
              else if (bd && typeof TextDecoder === 'function') {
                txt = new TextDecoder('utf-8').decode(bd.byteOffset !== undefined ? new Uint8Array(bd.buffer || bd, bd.byteOffset || 0, bd.byteLength) : bd);
              }
              if (txt !== null) {
                var o = JSON.parse(txt);
                window.__oqeeLicenseBodyKeys = Object.keys(o).join(',');
                window.__oqeeLicenseBodyShape = Object.keys(o).map(function (k) {
                  return k + ':' + (typeof o[k]);
                }).join(',');
              }
            } catch (e) { log('corps de licence inexploitable ' + e); }
          }
          if (url.indexOf('/license/') >= 0 && init && init.headers) {
            try {
              window.__oqeeLicenseHeaders = plainHeaders(init.headers);
              window.__oqeeLicenseInit = init;   // reference exacte : evite les erreurs de copie d'en-tetes
            } catch (e) {}
          }
          p.then(function (r) {
            log('fetch -> status=' + r.status + ' ' + (r.statusText || '') +
                ' type=' + r.type + ' redirected=' + r.redirected + ' ' + short(url));
            if (url.indexOf('/license/') >= 0) {
              r.clone().text().then(function (txt) {
                window.__oqeeLicenseResponseKind = 'status=' + r.status + ' ' +
                  (r.headers.get('content-type') || '?') + ' ' + txt.length + ' octets' +
                  (txt.charAt(0) === '{' ? ' cles=' + Object.keys(JSON.parse(txt)).join(',') : '');
                try {
                  var o = JSON.parse(txt);
                  var f = ['license', 'licenseResponse', 'licence', 'keyResponse'].filter(function (k) { return k in o; });
                  window.__oqeeLicenseResponseKind += ' champsLicence=' + (f.join(',') || 'aucun');
                  if (o.result && typeof o.result === 'object') {
                    window.__oqeeLicenseResponseKind += ' result=' + Object.keys(o.result).map(function (k) {
                      var v = o.result[k];
                      return k + ':' + (typeof v) + (v && v.length !== undefined ? '(' + v.length + ')' : '');
                    }).join(',');
                  }
                } catch (e) {}
              }, function () {});
            }
          }, function (e) {
            log('fetch FAIL ' + (e && e.name) + ': ' + (e && e.message) + ' ' + short(url));
          });
        }
        return p;
      };
    }
    var oopen = XMLHttpRequest.prototype.open;
    var osend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      this.__m = method; this.__u = url;
      return oopen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      var self = this;
      if (RE.test(String(self.__u))) {
        log('xhr ' + self.__m + ' ' + short(self.__u));
        self.addEventListener('error', function () {
          log('xhr ERROR status=' + self.status + ' readyState=' + self.readyState + ' ' + short(self.__u));
        });
        self.addEventListener('abort', function () {
          log('xhr ABORT status=' + self.status + ' ' + short(self.__u));
        });
        self.addEventListener('loadend', function () {
          log('xhr LOADEND status=' + self.status + ' len=' + (self.responseText ? String(self.responseText).length : 'n/a') +
              ' ' + short(self.__u));
        });
      }
      return osend.apply(this, arguments);
    };
  });

  log('script d observation installe');
})();
"""
}
