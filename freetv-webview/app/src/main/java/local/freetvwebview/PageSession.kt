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

import android.util.Log
import android.webkit.WebView
import org.json.JSONObject

/**
 * Recupere aupres de la page connectee ce dont la voie native a besoin : URL du manifeste en
 * cours, URL du serveur de licence, en-tetes deja utilises par Free pour cette requete et les
 * identifiants de cle publiquement declares dans le manifeste.
 *
 * Les valeurs (jetons) restent en memoire de l'application, ne sont ni journalisees ni ecrites
 * sur disque ; seuls leur nombre et leur nom sont logs.
 *
 * IMPORTANT : evaluateJavascript est asynchrone et sa reponse est livree sur le fil UI.
 * Il ne faut donc JAMAIS attendre cette reponse sur le fil UI : c'est ce qui produisait
 * « session: page sans reponse » + « WatchDog: Hang detected for process: MainThread », et
 * cela affamait le lecteur (les ajouts aux SourceBuffer se font aussi sur le fil UI).
 */
object PageSession {

    private const val TAG = "FreeTvWebView"

    private const val COLLECT_JS = """
(function () {
  function plain(h) {
    var out = {};
    if (!h) { return out; }
    if (typeof h.forEach === 'function') { h.forEach(function (v, k) { out[k] = v; }); return out; }
    for (var k in h) { out[k] = h[k]; }
    return out;
  }
  var body = window.__oqeeLicenseInit && window.__oqeeLicenseInit.body;
  return JSON.stringify({
    manifest: window.__oqeeManifestUrl || '',
    license: window.__oqeeLicenseUrl || '',
    headers: plain(window.__oqeeLicenseHeaders),
    kids: (window.__oqeeKids || []).join(','),
    bodyKind: body ? (typeof body) + ':' + (body.length || body.byteLength || 0) : 'aucun',
    bodyKeys: window.__oqeeLicenseBodyKeys || '',
    bodyShape: window.__oqeeLicenseBodyShape || '',
    responseKind: window.__oqeeLicenseResponseKind || ''
  });
})()
"""

    /**
     * Interroge la page puis rappelle onResult (avec la reponse deja appliquee a SessionBridge).
     * A appeler depuis le fil UI : rien n'est attendu ici, le fil UI reste disponible pour la page.
     */
    fun refresh(view: WebView, onResult: (Boolean) -> Unit) {
        try {
            view.evaluateJavascript(COLLECT_JS) { raw ->
                val ready = try {
                    applyRaw(raw)
                } catch (t: Throwable) {
                    Log.w(TAG, "session: reponse de page inexploitable (${t::class.java.simpleName})")
                    false
                }
                onResult(ready)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "session: interrogation de la page impossible (${t::class.java.simpleName})")
            onResult(false)
        }
    }

    private fun applyRaw(raw: String?): Boolean {
        if (raw == null) {
            Log.w(TAG, "session: page sans reponse")
            return false
        }
        // evaluateJavascript renvoie une chaine JSON encodee : on la decode.
        val decoded = try {
            org.json.JSONArray("[$raw]").getString(0)
        } catch (_: Throwable) {
            raw
        }
        val json = JSONObject(decoded)
        val manifest = json.optString("manifest")
        val license = json.optString("license")
        val headersJson = json.optJSONObject("headers")
        val headers = mutableMapOf<String, String>()
        if (headersJson != null) {
            for (name in headersJson.keys()) {
                headers[name] = headersJson.getString(name)
            }
        }
        if (manifest.isNotEmpty()) {
            SessionBridge.manifestUrl = manifest
        }
        if (license.isNotEmpty()) {
            SessionBridge.licenseUrl = license
        }
        if (headers.isNotEmpty()) {
            SessionBridge.licenseHeaders = headers
            Log.i(TAG, "session: " + headers.size + " en-tetes de licence memorises (" +
                headers.keys.joinToString(", ") + ")")
        }
        val kids = json.optString("kids").split(',').filter { it.isNotBlank() }
        if (kids.isNotEmpty() && kids != SessionBridge.keyIds) {
            SessionBridge.keyIds = kids
            Log.i(TAG, "session: identifiants de cle du manifeste = ${kids.joinToString(", ")}")
        }
        SessionBridge.licenseBodyKind = json.optString("bodyKind")
        if (json.optString("bodyKeys").isNotEmpty()) {
            SessionBridge.licenseBodyKeys = json.optString("bodyKeys")
            Log.i(TAG, "session: corps de licence de la page : " + json.optString("bodyKind") +
                " cles=" + json.optString("bodyKeys") +
                " forme=" + json.optString("bodyShape"))
        }
        if (json.optString("responseKind").isNotEmpty()) {
            Log.i(TAG, "session: reponse de licence de la page : " + json.optString("responseKind"))
        }
        Log.i(TAG, "session: ${SessionBridge.summary()}")
        return manifest.isNotEmpty()
    }
}
