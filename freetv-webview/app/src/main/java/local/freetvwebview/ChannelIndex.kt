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
import org.json.JSONArray
import org.json.JSONObject

/**
 * Index des chaines de Free TV, relu aupres des API que la page utilise deja
 * (api/v1/channel_list, api/v1/channels — memes en-tetes que la page). Sert a trouver
 * l'identifiant de chaine a ouvrir (TF1, M6, ...). Seuls des noms, numeros et identifiants
 * publics sont journalises : aucun jeton n'est loggue.
 */
object ChannelIndex {

    private const val TAG = "FreeTvWebView"

    /**
     * Boutiques utilisees par la page elle-meme. Mesure dans logcat (hook fetch) :
     *  - /api/v1/epg/all/<epoch>  -> grille complete : toutes les chaines avec id, nom, numero
     *  - /api/v1/channel_list, /api/v1/channels -> 404 sans parametres (gardes en repli)
     * L'URL de direct est ensuite https://tv.free.fr/channel/<id>/play (id = channel_id).
     */
    private fun endpoints(): List<String> {
        val slot = System.currentTimeMillis() / 1000 / 3600 * 3600
        return listOf(
            // L'espace personnel de l'utilisateur porte la liste des chaines du direct avec
            // leurs numeros : ce sont ces entrees la qu'on cherche.
            "https://api.oqee.net/api/v1/user/home",
            "https://api.oqee.net/api/v1/epg/all/$slot",
            "https://api.oqee.net/api/v1/epg/all/$slot?with_channels=1",
            "https://api.oqee.net/api/v1/channel_list",
        )
    }

    private val ID_KEYS = listOf("channel_id", "id", "oqee_id", "service_id", "portal_id")
    private val NAME_KEYS = listOf("name", "label", "title", "short_name", "chain_name")
    private val EXTRA_KEYS = listOf("number", "canonical_name", "slug", "service_id", "url")

    /** L'appel reseau ne peut pas se faire sur le fil UI : il part sur un fil dedie. */
    fun logChannels(researches: List<String>) {
        Thread { logChannelsNow(researches) }.start()
    }

    private fun logChannelsNow(researches: List<String>) {
        var root: Any? = null
        var usedEndpoint = ""
        var bytes = 0
        for (endpoint in endpoints()) {
            val answer = NativeHttp.get(endpoint, SessionBridge.requestHeaders())
            if (answer == null || answer.status !in 200..299) {
                Log.w(TAG, "chaines: $endpoint indisponible (${answer?.status ?: "aucune reponse"})")
                continue
            }
            val parsed = try {
                val text = answer.text()
                if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text)
            } catch (t: Throwable) {
                Log.w(TAG, "chaines: reponse inexploitable de $endpoint (${answer.status}, " +
                    "${answer.body.size} octets, content-type=${answer.contentType})")
                continue
            }
            root = parsed
            usedEndpoint = endpoint
            bytes = answer.body.size
            break
        }
        if (root == null) {
            return
        }

        val found = ArrayList<Triple<String, String, String>>()
        collect(root, found, 0)
        val distinct = LinkedHashSet(found)
        Log.i(TAG, "chaines: ${distinct.size} entrees id/nom lues sur $usedEndpoint ($bytes octets)")
        val numbered = distinct.filter { it.third.contains("number=") }
        Log.i(TAG, "chaines: ${numbered.size} entrees avec un numero (chaines du direct)")
        for ((id, name, extra) in numbered.take(40)) {
            Log.i(TAG, "chaines: direct id=$id nom=$name $extra " +
                "(url https://tv.free.fr/channel/$id/play)")
        }
        for (needle in researches) {
            val hits = distinct.filter { it.second.contains(needle, true) }
            if (hits.isEmpty()) {
                Log.i(TAG, "chaines: rien pour « $needle »")
            }
            for ((id, name, extra) in hits.take(10)) {
                Log.i(TAG, "chaines: « $needle » -> id=$id nom=$name $extra " +
                    "(url https://tv.free.fr/channel/$id/play)")
            }
        }
        for ((id, name, extra) in distinct.take(60)) {
            Log.d(TAG, "chaines: id=$id nom=$name $extra")
        }
    }

    private fun collect(node: Any, out: MutableList<Triple<String, String, String>>, depth: Int) {
        if (depth > 9 || out.size >= 400) {
            return
        }
        when (node) {
            is JSONObject -> {
                val id = ID_KEYS.firstNotNullOfOrNull { key -> node.optString(key).takeIf { it.isNotEmpty() } }
                val name = NAME_KEYS.firstNotNullOfOrNull { key -> node.optString(key).takeIf { it.isNotEmpty() } }
                if (id != null && name != null) {
                    val extra = EXTRA_KEYS.mapNotNull { key ->
                        node.optString(key).takeIf { it.isNotEmpty() }?.let { "$key=$it" }
                    }.joinToString(" ")
                    out += Triple(id, name, extra)
                }
                for (key in node.keys()) {
                    collect(node.get(key), out, depth + 1)
                }
            }
            is JSONArray -> {
                for (index in 0 until node.length()) {
                    collect(node.get(index), out, depth + 1)
                }
            }
        }
    }
}
