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
import android.webkit.CookieManager

/**
 * Memoire de session partage entre le WebView et la voie native.
 *
 * Le WebView sert uniquement a obtenir ce que l'utilisateur a deja obtenu : la page connectee
 * nous fournit l'URL du manifeste en cours et les en-tetes que Free lui-meme utilise pour
 * demander une licence. La voie native (MediaDrm systeme + MediaCodec) les reutilise telle
 * quelle, sans jamais les modifier ni les forcer.
 *
 * Regles volontaires :
 *  - les jetons (authorization, x-fbx-rights-token, cookies) ne sont JAMAIS journalises,
 *    seulement leur nom ;
 *  - la confiance TLS hors validation n'est accordee qu'apres le consentement explicite
 *    demande a l'utilisateur, pour une duree limitee, et seulement pour les domaines de Free.
 */
object SessionBridge {

    private const val TAG = "FreeTvWebView"

    /** Duree de validite du consentement TLS obtenu a l'ecran. */
    private const val CONSENT_MINUTES = 15L

    /** Fin de validite du consentement (lu par plusieurs fils : un seul champ partage). */
    @Volatile private var consentUntilMs = 0L

    /** Contexte applicatif : sert a la voie native pour charger le magasin de confiance. */
    @Volatile
    var appContext: android.content.Context? = null

    fun bindContext(context: android.content.Context) {
        appContext = context.applicationContext
    }

    @Volatile
    var manifestUrl: String = ""

    @Volatile
    var licenseUrl: String = "https://license.oqee.net/api/v1/live/license/widevine"

    /** En-tetes tels que recus de la page (valeurs conservees en memoire, jamais ecrites). */
    @Volatile
    var licenseHeaders: Map<String, String> = emptyMap()

    /**
     * En-tetes que la voie native ajoute elle-meme a ceux de la page. Seul usage aujourd'hui :
     * le jeton `X-Fbx-Cat-5-Token` livre par Free apres la saisie du code parental (mesure sur
     * le bundle tv.free.fr du 04/11, `web/index-CCrbGUxu.js` : la requete de licence porte
     * `Authorization`, `X-Fbx-Rights-Token`, `X-Oqee-Platform`, et quand il y a lieu
     * `X-Fbx-Cat-5-Token` et `X-Fbx-Promo-Token`).
     */
    @Volatile
    var extraHeaders: Map<String, String> = emptyMap()

    /** En-tetes reellement utilises par la voie native : ceux de la page, plus les notres. */
    fun requestHeaders(): Map<String, String> =
        if (extraHeaders.isEmpty()) licenseHeaders else licenseHeaders + extraHeaders

    /** Corps exact utilise par la page pour sa requete de licence (comparaison de diagnostic). */
    @Volatile
    var licenseBodyKind: String = ""

    /** Noms des champs du corps envoye par la page (valeurs jamais conservees ni journalisees). */
    @Volatile
    var licenseBodyKeys: String = ""

    /** Identifiants de cle publiquement declares dans le manifeste (cenc:default_KID Widevine). */
    @Volatile
    var keyIds: List<String> = emptyList()

    fun grantConsent(reason: String) {
        consentUntilMs = System.currentTimeMillis() + CONSENT_MINUTES * 60_000L
        Log.w(TAG, "session: consentement TLS accorde pour $CONSENT_MINUTES min ($reason)")
    }

    /** Le consentement a-t-il encore cours ? (bornes de validite verifiees a chaque usage) */
    fun consentValid(): Boolean = System.currentTimeMillis() < consentUntilMs

    fun consentRemainingMinutes(): Long =
        if (consentValid()) ((consentUntilMs - System.currentTimeMillis() + 59_999) / 60_000L) else 0L

    /** Cookies de la session de navigation, pour la requête native (jamais journalises). */
    fun cookiesFor(url: String): String {
        return try {
            CookieManager.getInstance().getCookie(url).orEmpty()
        } catch (t: Throwable) {
            Log.d(TAG, "session: cookies indisponibles pour ${android.net.Uri.parse(url).host}")
            ""
        }
    }

    /** resume lisible, sans aucune valeur sensible. */
    fun summary(): String {
        val manifestHost = android.net.Uri.parse(manifestUrl).host ?: "(aucune)"
        val licenseHost = android.net.Uri.parse(licenseUrl).host ?: "(aucune)"
        return "manifeste=" + (if (manifestUrl.isEmpty()) "aucun" else manifestHost) +
            " licence=" + licenseHost +
            " entetes=" + licenseHeaders.size +
            (if (extraHeaders.isEmpty()) "" else "+" + extraHeaders.size) +
            " kids=" + (if (keyIds.isEmpty()) "aucun" else keyIds.joinToString(",")) +
            " consentementTLS=" + (if (consentValid()) "${consentRemainingMinutes()} min" else "aucun")
    }
}
