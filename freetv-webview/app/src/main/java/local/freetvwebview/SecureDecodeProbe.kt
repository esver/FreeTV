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

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaCrypto
import android.media.MediaDrm
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.util.UUID

/**
 * Test de la voie "decodage securise" (celle qu'utilise Kodi : git/xbmc
 * xbmc/cores/VideoPlayer/DVDCodecs/Video/DVDVideoCodecAndroidMediaCodec.cpp, qui ajoute
 * le suffixe ".secure" au nom du decodeur quand le contenu exige un chemin protege).
 *
 * Mesure precedente (log 0917a) : une fois le manifeste filtre sur H.264, Chromium cree le
 * decodeur NON securise OMX.MTK.VIDEO.DECODER.AVC puis appelle queueSecureInputBuffer :
 *   MediaCodec$CryptoException: Error decrypting data: insufficient output protection
 * Autrement dit les licences Free exigent un chemin de sortie protege, et le WebView a choisi
 * un decodeur qui ne l'offre pas.
 *
 * Ce test compare, avec le MediaDrm du systeme (niveau L1) :
 *  - un decodeur NON securise (temoin : doit echouer comme dans le WebView),
 *  - le decodeur ".secure" equivalent (peut echouer aussi, mais pour une autre raison).
 *
 * Aucune cle n'est extraite et aucun contenu n'est dechiffre : les echantillons soumis sont
 * des octets sans valeur. Le seul renseignement cherche est le type d'erreur renvoye par la
 * session DRM, ce qui dit si l'appareil sait offrir la protection de sortie demandee.
 */
object SecureDecodeProbe {

    private const val TAG = "FreeTvWebView"
    private val WIDEVINE = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    private const val LICENSE_URL = "https://license.oqee.net/api/v1/live/license/widevine"

    fun run(surface: Surface) {
        Log.i(TAG, "secure: ===== test decodage securise =====")
        for (name in candidateDecoders()) {
            testDecoder(name, surface)
        }
        Log.i(TAG, "secure: ===== fin test decodage securise =====")
    }

    private fun candidateDecoders(): List<String> {
        val out = ArrayList<String>()
        try {
            for (info in MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos) {
                if (info.isEncoder) {
                    continue
                }
                val mimeChecked = "video/avc"
                val caps = try {
                    info.getCapabilitiesForType(mimeChecked)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                val secureCap = caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                if (info.name.endsWith(".secure") || secureCap) {
                    out += info.name
                } else if (mimeChecked == "video/avc") {
                    out += info.name   // temoin : decodeur non securise, doit echouer comme dans le WebView
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "secure: enumeration impossible : ${t::class.java.simpleName} ${t.message}")
        }
        if (out.isEmpty()) {
            Log.w(TAG, "secure: aucun decodeur H.264 securise trouve, test sur les decodeurs standards")
            out += listOf("OMX.MTK.VIDEO.DECODER.AVC", "OMX.google.h264.decoder")
        }
        Log.i(TAG, "secure: decodeurs testes = ${out.joinToString(", ")}")
        return out
    }

    private fun cryptoCodes(e: android.media.MediaCodec.CryptoException): String {
        // getErrorCode()/getVendorError() n'existent pas tous sur Android 7 : reflexion.
        val parts = ArrayList<String>()
        for (name in listOf("getErrorCode", "getVendorError", "getOemError")) {
            try {
                parts += "$name=${MediaCodec.CryptoException::class.java.getMethod(name).invoke(e)}"
            } catch (_: Throwable) {
            }
        }
        return parts.joinToString(", ").ifEmpty { "indisponibles" }
    }

    private fun testDecoder(codecName: String, surface: Surface) {
        var drm: MediaDrm? = null
        var codec: MediaCodec? = null
        var session: ByteArray? = null
        try {
            drm = MediaDrm(WIDEVINE)
            session = drm.openSession()
            Log.i(TAG, "secure: $codecName -> session DRM ouverte (${session.size} octets)")

            try {
                val request = drm.getKeyRequest(session, null, LICENSE_URL, MediaDrm.KEY_TYPE_STREAMING, null)
                Log.i(TAG, "secure: $codecName -> demande de licence construible (${request.data.size} octets, url=${request.defaultUrl})")
            } catch (t: Throwable) {
                Log.w(TAG, "secure: $codecName -> demande de licence impossible : ${t::class.java.simpleName} ${t.message}")
            }

            val crypto = MediaCrypto(WIDEVINE, session)
            codec = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat("video/avc", 640, 360)
            codec.configure(format, surface, crypto, 0)
            Log.i(TAG, "secure: $codecName -> configure(format, surface, crypto) OK")
            codec.start()

            var index = -1
            var tries = 0
            while (index < 0 && tries < 6) {
                index = codec.dequeueInputBuffer(5000)
                tries++
            }
            if (index < 0) {
                Log.w(TAG, "secure: $codecName -> aucun tampon d'entree apres ${tries} x 5 s")
                return
            }
            val buffer = codec.getInputBuffer(index) ?: return
            buffer.clear()
            buffer.put(ByteArray(64) { (it % 251).toByte() })   // octets sans valeur : rien a dechiffrer

            val info = MediaCodec.CryptoInfo()
            info.set(
                1,
                intArrayOf(6),
                intArrayOf(58),
                ByteArray(16),
                ByteArray(16),
                1,
            )
            codec.queueSecureInputBuffer(index, 0, info, 0L, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            Log.i(TAG, "secure: $codecName -> queueSecureInputBuffer accepte : protection de sortie disponible")
        } catch (e: android.media.MediaCodec.CryptoException) {
            Log.e(TAG, "secure: $codecName -> CryptoException : ${e.message} (codes ${cryptoCodes(e)})")
        } catch (e: Exception) {
            Log.e(TAG, "secure: $codecName -> echec ${e::class.java.simpleName} : ${e.message}")
        } finally {
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            try {
                if (session != null) {
                    drm?.closeSession(session)
                }
            } catch (_: Throwable) {
            }
            try {
                drm?.close()
            } catch (_: Throwable) {
            }
        }
    }
}
