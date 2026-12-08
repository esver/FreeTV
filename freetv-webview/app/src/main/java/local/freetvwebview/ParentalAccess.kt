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
import org.json.JSONObject

/**
 * Deverrouillage des contenus qui exigent le code parental Free (mesure du 07/12 : la 801
 * Playboy TV est marquee `adult: true` dans le plan de service, et ni la page tv.free.fr ni
 * notre licence n'en recoivent le manifeste tant que le code n'a pas ete saisi).
 *
 * Le code n'est pas un secret que nous inventons : c'est celui que l'abonne a defini chez Free.
 * Le bundle de tv.free.fr (`web/index-CCrbGUxu.js`, releve le 04/11) montre l'echange exact :
 * `POST /api/v1/user/cat5_token` avec `{ "parental_code": "<code>" }` sous le jeton OQEE, puis
 * le jeton recu part dans l'en-tete `X-Fbx-Cat-5-Token` des requetes de lecture et de licence
 * (l'APK officiel fait la meme chose dans son `ParentalTokenService`).
 *
 * Regles : ni le code ni le jeton ne sont journalises ni enregistres sur le disque. Le jeton vit
 * le temps de la session de l'application, comme chez Free.
 */
object ParentalAccess {

    private const val TAG = "FreeTvWebView"

    /** Echange du code parental contre un jeton de session (nommes dans le bundle web). */
    private const val ENDPOINT = "https://api.oqee.net/api/v1/user/cat5_token"
    private const val HEADER = "X-Fbx-Cat-5-Token"

    /** Le jeton de deverrouillage est-il deja en place pour cette session ? */
    fun unlocked(): Boolean = SessionBridge.extraHeaders.containsKey(HEADER)

    /**
     * Oublie le jeton : sert quand Free le refuse alors qu'il est en place (jeton periime en
     * cours de session). Sans lui le lecteur relancerait la licence avec un jeton refuse.
     */
    fun forget() {
        if (SessionBridge.extraHeaders.containsKey(HEADER)) {
            SessionBridge.extraHeaders = SessionBridge.extraHeaders - HEADER
            Log.i(TAG, "parental: jeton oublie, un nouveau deverrouillage sera demande")
        }
    }

    /**
     * Tente le deverrouillage. Rend un libelle pour l'ecran ou le journal — jamais le code,
     * jamais le jeton. `bad_parental_code` est le cas ou l'utilisateur s'est trompe : Free
     * repond alors `attempts_left` et `wait_time` (le compte se verrouille un moment).
     */
    fun unlock(code: String): String {
        val digits = code.trim()
        if (digits.length < 4 || !digits.all { it.isDigit() }) {
            return "code parental attendu : 4 chiffres"
        }
        if (unlocked()) {
            return "deverrouillage parental deja en place pour cette session"
        }
        val body = JSONObject().put("parental_code", digits).toString()
        val answer = NativeHttp.postJson(ENDPOINT, body, SessionBridge.requestHeaders())
        if (answer == null) {
            return "code parental : aucune reponse de api.oqee.net"
        }
        if (answer.status < 200 || answer.status > 299) {
            return "code parental : HTTP " + answer.status + " de api.oqee.net"
        }
        val parsed = try {
            JSONObject(answer.text())
        } catch (t: Throwable) {
            return "code parental : reponse non JSON (" + answer.body.size + " o)"
        }
        if (!parsed.optBoolean("success", false)) {
            val error = parsed.optJSONObject("error")
            val why = error?.optString("code").orEmpty().ifEmpty { "code absent" }
            val attente = error?.optInt("wait_time", 0) ?: 0
            Log.w(TAG, "parental: Free refuse ($why${if (attente > 0) " · attente $attente s" else ""})")
            return when (why) {
                "bad_parental_code" -> "code parental refuse" +
                    (if (attente > 0) " · reessai dans $attente s" else "")
                "undefined_parental_code" -> "aucun code parental defini chez Free"
                else -> "code parental refuse : $why"
            }
        }
        // Le web fait `setRequestToken(CAT5, reponse.result)` : le jeton est le `result` lui-meme.
        // Les deux formes sont acceptees au cas ou Free emballe le jeton dans un objet.
        val direct = parsed.optString("result", "")
        val token = direct.takeIf { it.isNotBlank() && !it.startsWith("{") }
            ?: parsed.optJSONObject("result")?.let { objet ->
                listOf("token", "cat5_token", "cat5Token").firstNotNullOfOrNull { cle ->
                    objet.optString(cle).takeIf { valeur -> valeur.isNotEmpty() }
                }
            }.orEmpty()
        if (token.isBlank()) {
            Log.w(TAG, "parental: reponse sans jeton (champs=" + parsed.keys().asSequence().joinToString(",") + ")")
            return "code parental : reponse sans jeton"
        }
        SessionBridge.extraHeaders = SessionBridge.extraHeaders + (HEADER to token)
        // Le jeton n'est pas journalise : seule sa longueur est annoncee, comme pour les cles.
        val profil = if (token.all { it.isLetterOrDigit() || "._~+/=-".contains(it) }) "base64/base64url"
            else "autre"
        Log.i(TAG, "parental: jeton recu (${token.length} caracteres, $profil)")
        return "deverrouillage parental accorde"
    }
}
