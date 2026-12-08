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

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDrm
import android.os.Build
import android.util.Log
import java.security.MessageDigest
import java.util.UUID

/**
 * Sonde des capacites DRM/decodage NATIVES de la TV (MediaDrm du systeme, pas le CDM
 * logiciel du WebView).
 *
 * Interet : le WebView de cette TV utilise Widevine niveau L3 (log "Create MediaDrmBridge
 * with level L3"), alors que le systeme declare un CDM Widevine. Connaitre le niveau reel
 * (L1 ou L3), l'etat de provisionning et la presence de decodeurs ".secure" dit si une
 * lecture materielle H.264 + MediaCodec/Crypto (modele Kodi / inputstream.adaptive, voir
 * git/xbmc/xbmc/platform/android/media/drm/MediaDrmCryptoSession.cpp) serait possible.
 *
 * Lecture seule : aucune cle n'est extraite, aucune licence n'est demandee, aucun reglage
 * de securite (HDCP, securityLevel) n'est force.
 */
object NativeDrmProbe {

    private const val TAG = "FreeTvWebView"
    private val WIDEVINE = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    private val MIME_TYPES = listOf(
        "video/avc", "video/hevc", "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "audio/mp4a-latm",
    )

    fun logCapabilities() {
        Log.i(TAG, "drm: ===== capacites natives ($TAG) =====")
        logWidevine()
        logDecoders()
        Log.i(TAG, "drm: ===== fin capacites natives =====")
    }

    private fun logWidevine() {
        var drm: MediaDrm? = null
        try {
            val supported = MediaDrm.isCryptoSchemeSupported(WIDEVINE)
            Log.i(TAG, "drm: MediaDrm.isCryptoSchemeSupported(widevine) = $supported")
            if (!supported) {
                Log.w(TAG, "drm: pas de CDM Widevine systeme : seule la voie WebView (L3) existe")
                return
            }
            drm = MediaDrm(WIDEVINE)

            logProp(drm, "securityLevel")
            logProp(drm, "version")
            logProp(drm, "description")
            logProp(drm, "contentDecryptVer")
            logProp(drm, "hdcpLevel")

            try {
                val id = drm.getPropertyByteArray("deviceUniqueId")
                val sha = MessageDigest.getInstance("SHA-256").digest(id)
                Log.i(TAG, "drm: deviceUniqueId present (${id.size} octets, sha256 ${sha.take(6).joinToString("") { "%02x".format(it) }}...)")
            } catch (t: Throwable) {
                Log.w(TAG, "drm: deviceUniqueId indisponible : ${t::class.java.simpleName} ${t.message}")
            }

            // Ces methodes ont disparu du SDK (API 33+) mais existent encore sur Android 7 :
            // appel par reflexion, sans provoquer de provisionnement (aucune requete reseau).
            try {
                val method = MediaDrm::class.java.getMethod("isProvisioningRequired", ByteArray::class.java)
                val needed = method.invoke(drm, null)
                Log.i(TAG, "drm: provisionnement requis = $needed")
            } catch (t: Throwable) {
                Log.d(TAG, "drm: isProvisioningRequired indisponible : ${t::class.java.simpleName}")
            }

            try {
                val request = drm.provisionRequest
                Log.i(TAG, "drm: provisionnement possible (demande de ${request.data.size} octets, url defaut=${request.defaultUrl})")
            } catch (_: android.media.NotProvisionedException) {
                Log.w(TAG, "drm: CDM systeme NON provisionne")
            } catch (t: Throwable) {
                Log.d(TAG, "drm: getProvisionRequest non evalue : ${t::class.java.simpleName}")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "drm: sonde MediaDrm en echec : ${t::class.java.simpleName} ${t.message}")
        } finally {
            try {
                if (Build.VERSION.SDK_INT >= 28) drm?.close() else drm?.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun logProp(drm: MediaDrm, name: String) {
        try {
            Log.i(TAG, "drm: ${name} = ${drm.getPropertyString(name)}")
        } catch (t: Throwable) {
            Log.w(TAG, "drm: ${name} indisponible (${t::class.java.simpleName})")
        }
    }

    private fun logDecoders() {
        // ALL_CODECS inclut les decodeurs ".secure" (chemin protege, niveau L1) ;
        // REGULAR_CODECS est la vue usable par la plupart des lecteurs (dont Chromium/WebView).
        for (mode in listOf(MediaCodecList.ALL_CODECS, MediaCodecList.REGULAR_CODECS)) {
            val label = if (mode == MediaCodecList.ALL_CODECS) "ALL_CODECS" else "REGULAR_CODECS"
            val secure = try {
                MediaCodecList(mode).codecInfos.filter { !it.isEncoder && it.name.endsWith(".secure") }
                    .joinToString(", ") { it.name }.ifEmpty { "aucun" }
            } catch (t: Throwable) {
                "enumeration impossible"
            }
            Log.i(TAG, "codec: decodeurs .secure visibles en $label = $secure")
        }
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        for (mime in MIME_TYPES) {
            val matches = ArrayList<String>()
            for (info in list.codecInfos) {
                if (info.isEncoder) {
                    continue
                }
                val caps = try {
                    info.getCapabilitiesForType(mime)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                val secure = info.name.endsWith(".secure")
                val securePlayback = try {
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                } catch (_: Throwable) {
                    false
                }
                matches += "${info.name}${if (securePlayback) " [secure-playback]" else ""}${if (secure) " [secure]" else ""}"
            }
            if (matches.isEmpty()) {
                Log.w(TAG, "codec: $mime -> aucun decodeur")
            } else {
                Log.i(TAG, "codec: $mime -> ${matches.joinToString(", ")}")
            }
        }
    }
}
