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

/**
 * Test du point qui decide de tout le reste : le MediaDrm du SYSTEME (niveau L1, celui que
 * Kodi/utiliserait) peut-il obtenir une licence aupres de Free pour ce contenu, puis la
 * fournir a une session DRM ?
 *
 * Le contexte est different de celui du WebView : le WebView demande une session Widevine de
 * niveau L3 et se fait refuser le dechiffrement par MediaCodec ("insufficient output
 * protection", log 0926), alors que la session systeme L1 est acceptee par les decodeurs
 * (test SecureDecodeProbe, log 0925).
 *
 * Ce qui est fait : demande de licence au serveur de Free avec la session de navigation deja
 * connectee (mêmes cookies, mêmes en-tetes que la page), puis remise de la reponse a la
 * session DRM, puis lecture des ETATS de cle (usable / expired / ...). Rien d'autre : aucune
 * cle n'est lue ni extraite, aucun echantillon dechiffre, aucun contenu en clair n'est produit.
 *
 * Le POST part en HTTP natif (NativeHttp) : certificat valide contre les racines du systeme
 * plus la racine publique Let's Encrypt embarquee, allowlist des domaines de Free. Le chemin
 * precedent (fetch declenche depuis la page) retombait sur ERR_CERT_AUTHORITY_INVALID (-202)
 * rapporte ensuite comme une erreur CORS, et faisait attendre le fil UI.
 */
object NativeLicenseProbe {

    private const val TAG = "FreeTvWebView"

    /** Utilise seulement si la page n'a rien expose : direct de demonstration public. */
    private const val DEMO_MANIFEST = "https://api-proxad.oqee.net/playlist/v1/live/612/1/live.mpd"

    fun run() {
        val headers = SessionBridge.requestHeaders()
        if (headers.isEmpty()) {
            Log.w(TAG, "licence: aucun en-tete de licence capture depuis la page : la demande " +
                "sera tres probablement refusee (laisser le direct demarrer d'abord)")
        }
        Thread {
            val variants = buildVariants()
            if (variants.isEmpty()) {
                Log.w(TAG, "licence: rien a soumettre au CDM (ni PSSH ni KID)")
                return@Thread
            }
            val drm = NativeLicense.openDrm() ?: run {
                Log.w(TAG, "licence: CDM systeme indisponible")
                return@Thread
            }
            try {
                for (variant in variants) {
                    try {
                        testVariant(drm, variant)
                    } catch (t: Throwable) {
                        Log.e(TAG, "licence: variante=${variant.label} echec " +
                            "${t::class.java.simpleName} : ${t.message}")
                    }
                }
            } finally {
                try {
                    drm.close()
                } catch (_: Throwable) {
                }
                Log.i(TAG, "licence: ===== fin test =====")
            }
        }.start()
    }

    /**
     * Init data a soumettre au CDM, dans l'ordre d'interet : le PSSH du manifeste (parcours
     * Kodi/Shaka), puis les KID declares, puis les KID concateneés.
     */
    private fun buildVariants(): List<NativeLicense.InitVariant> {
        val manifestUrl = SessionBridge.manifestUrl.ifEmpty { DEMO_MANIFEST }
        val manifest = NativeHttp.get(manifestUrl, SessionBridge.requestHeaders())
        val xml = if (manifest != null && manifest.status in 200..299) manifest.text() else ""
        if (xml.isEmpty()) {
            Log.w(TAG, "licence: manifeste indisponible (${manifest?.status ?: "aucune reponse"})")
            return emptyList()
        }
        val pssh = Mpd.widevinePssh(xml)
        val kids = Mpd.allKids(xml)
        Log.i(TAG, "licence: init data disponibles depuis ${android.net.Uri.parse(manifestUrl).host} : " +
            "pssh=" + (pssh?.size ?: 0) + " o, kid=" + kids.size)

        val out = ArrayList<NativeLicense.InitVariant>()
        if (pssh != null) {
            out.add(NativeLicense.InitVariant("pssh", pssh))
        }
        for (kid in kids.take(2)) {
            out.add(NativeLicense.InitVariant("kid-${kid.take(8)}", NativeLicense.hexToBytes(kid)))
        }
        if (kids.size > 1) {
            out.add(NativeLicense.InitVariant("kids", kids.fold(ByteArray(0)) { acc, hex ->
                acc + NativeLicense.hexToBytes(hex)
            }))
        }
        return out
    }

    private fun testVariant(drm: android.media.MediaDrm, variant: NativeLicense.InitVariant) {
        Log.i(TAG, "licence: ===== variante ${variant.label} =====")
        var session: ByteArray? = null
        try {
            session = drm.openSession()
            val outcome = NativeLicense.obtain(drm, session, listOf(variant), SessionBridge.licenseUrl)
            Log.i(TAG, "licence: ${outcome.describe()}")
            if (outcome.usable) {
                Log.i(TAG, "licence: la voie native (CDM systeme + MediaCodec .secure) est ouverte")
            } else {
                Log.w(TAG, "licence: pas d'etat usable -> la voie native est refusee par Free")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "licence: echec ${t::class.java.simpleName} : ${t.message}")
        } finally {
            try {
                if (session != null) {
                    drm.closeSession(session)
                }
            } catch (_: Throwable) {
            }
        }
    }

}
