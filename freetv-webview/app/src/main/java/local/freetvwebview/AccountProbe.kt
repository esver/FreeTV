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
 * Sonde des points d'entree du compte (banc : --es probeaccount true).
 *
 * Pourquoi : le cadenas de l'application Free ne depend pas du seul drapeau `free_access` du
 * plan. Le web calcule `isLocked = !(free_access || entitled)` ou `entitled` vient (a) d'une
 * liste d'identifiants de flux et (b) des packs du compte (`ln(...)` du bundle, appele avec
 * `service_plan.packs` et la liste des abonnements). Mesure du 07/12 sur le plan du jour : le
 * numero 35 (Eurosport 1, canal OQEE 150) n'a AUCUNE fenetre `promos` mais appartient au pack
 * 226 « Famille by Canal + Eurosport 1 - offert » — et sa licence est bien accordee sur la TV,
 * alors que le 31 (RMC Sport 1, canal 1487) n'est dans aucune fenetre et recoit
 * `need_subscription`. Les abonnements du compte (offerts compris) sont donc la piece qui
 * manque pour un cadenas aussi juste que chez Free.
 *
 * Cette sonde ne fait que LIRE (GET) et ne journalise que des noms de champs et des tailles :
 * aucun jeton, cookie ou valeur de token ne passe dans le journal.
 */
object AccountProbe {

    private const val TAG = "FreeTvWebView"

    private const val HOST = "https://api.oqee.net"

    /** Chemins releves dans le bundle de tv.free.fr (y$3 de web/index-CCrbGUxu.js). */
    private val CHEMINS = listOf(
        "/api/v3/user/rights_proxad",
        "/api/v1/user/services/subscriptions",
        "/api/v1/user/has_parental_code",
    )

    /** Champs dont la valeur ne doit jamais gagner le journal. */
    private val INTERDITS = listOf(
        "token", "authorization", "cookie", "password", "code", "secret", "key",
        "email", "identifier", "pin", "session", "rights")
        .map { it.lowercase() }

    fun run() {
        Thread {
            val entetes = SessionBridge.requestHeaders()
            Log.i(TAG, "sonde: ${CHEMINS.size} points d'entree du compte, " +
                "entetes=${entetes.size} (valeurs jamais journalisees)")
            for (chemin in CHEMINS) {
                sonde(chemin)
            }
        }.apply { name = "oqee-sonde"; start() }
    }

    private fun sonde(chemin: String) {
        val reponse = try {
            NativeHttp.get(HOST + chemin, SessionBridge.requestHeaders())
        } catch (t: Throwable) {
            Log.w(TAG, "sonde: $chemin impossible (${t::class.java.simpleName}: ${t.message})")
            return
        }
        if (reponse == null) {
            Log.w(TAG, "sonde: $chemin sans reponse")
            return
        }
        val corps = reponse.text()
        Log.i(TAG, "sonde: $chemin -> HTTP ${reponse.status}, ${reponse.body.size} o, " +
            "type=${reponse.contentType.take(40)}")
        val racine = try {
            if (corps.trimStart().startsWith("[")) JSONArray(corps) else JSONObject(corps)
        } catch (t: Throwable) {
            Log.i(TAG, "sonde: $chemin corps non JSON")
            return
        }
        decrire(racine, 0, chemin)
    }

    /** Arborescence lisible : noms de champs, tailles, quelques valeurs courtes non sensibles. */
    private fun decrire(noeud: Any, profondeur: Int, champ: String) {
        val marge = "  ".repeat(profondeur + 1)
        when (noeud) {
            is JSONObject -> {
                val champs = noeud.keys().asSequence().toList()
                Log.i(TAG, "sonde: $marge objet ${champs.size} champs = " +
                    champs.joinToString(",") { cle -> cle + ":" + nature(noeud.get(cle)) })
                if (profondeur < 3) {
                    for (cle in champs.take(24)) {
                        decrire(noeud.get(cle), profondeur + 1, cle)
                    }
                }
            }
            is JSONArray -> {
                Log.i(TAG, "sonde: $marge tableau ${noeud.length()} entrees")
                if (noeud.length() > 0 && profondeur < 4) {
                    decrire(noeud.get(0), profondeur + 1, champ)
                }
                // Un tableau de nombres (identifiants) : les premieres valeurs sont utiles.
                if (noeud.length() in 1..4096 && noeud.opt(0) is Number && profondeur < 4) {
                    val tete = StringBuilder()
                    for (index in 0 until minOf(noeud.length(), 12)) {
                        tete.append(noeud.opt(index)).append(',')
                    }
                    Log.i(TAG, "sonde: $marge identifiants (12 premiers) = $tete")
                }
            }
            else -> {
                // Aucune valeur n'est affichee pour un champ sensible ; les autres sont tronquees.
                val rendue = if (INTERDITS.any { champ.lowercase().contains(it) })
                    "(non journalisee, ${noeud?.toString()?.length ?: 0} caracteres)"
                else noeud.toString().take(40)
                Log.i(TAG, "sonde: $marge $champ = $rendue")
            }
        }
    }

    private fun nature(valeur: Any?): String = when (valeur) {
        is JSONObject -> "objet"
        is JSONArray -> "tableau"
        is Number -> "nombre"
        is Boolean -> "booleen"
        null -> "nul"
        else -> "texte"
    }
}
