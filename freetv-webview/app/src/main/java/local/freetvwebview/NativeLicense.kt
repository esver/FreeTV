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

import android.media.DeniedByServerException
import android.media.MediaDrm
import android.media.NotProvisionedException
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.util.UUID

/**
 * Obtention d'une licence aupres de Free avec le Widevine du SYSTEME (niveau L1), puis
 * remise de la reponse a une session de ce CDM.
 *
 * C'est le parcours d'une application native (même approche que Kodi +
 * inputstream.adaptive) : le MediaDrm du navigateur, lui, ouvre une session L3 et se fait
 * refuser le dechiffrement par le decodeur (log tv-freetv-0927 : "insufficient output
 * protection").
 *
 * Ce module ne fait que : demander, envoyer la demande au serveur de licence de Free avec les
 * en-tetes que la page utilise deja, fournir la reponse au CDM, puis lire les ETATS de cle.
 * Aucune cle n'est lue, aucun echantillon n'est dechiffre ici, aucune valeur sensible n'est
 * journalisee.
 */
object NativeLicense {

    private const val TAG = "FreeTvWebView"

    val WIDEVINE: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    /** Resultat d'une demande de licence, sans contenu de cle. */
    class Outcome(
        val httpStatus: Int,
        val keyResponseBytes: Int,
        val keyStatuses: Map<String, String>,
        val error: String?,
        /** Une reponse a ete acceptee par le CDM (licence ou certificat de service). */
        val provided: Boolean = false,
    ) {
        /**
         * MediaDrm.queryKeyStatus ne renvoie pas "usable" pour une licence de direct : la
         * politique du CDM est rendue par PlayAllowed (mesure tv-pssh-1054 : PlayAllowed=True,
         * LicenseType=Streaming, LicenseDurationRemaining=747).
         */
        val usable: Boolean
            get() {
                val policy = keyStatuses.entries.firstOrNull { (name, _) ->
                    name.equals("PlayAllowed", true)
                }
                if (policy != null) {
                    return policy.value.equals("true", true)
                }
                return keyStatuses.values.any { it.equals("usable", true) }
            }
        fun describe(): String =
            "HTTP $httpStatus, reponse ${keyResponseBytes} o, etats=" +
                (if (keyStatuses.isEmpty()) "aucun" else keyStatuses.entries.joinToString(", ") { "${it.key}=${it.value}" }) +
                (if (error != null) ", erreur=$error" else "")
    }

    fun openDrm(): MediaDrm? {
        return try {
            val drm = MediaDrm(WIDEVINE)
            Log.i(TAG, "drm: CDM systeme ouvert, securityLevel=${securityLevel(drm)}")
            drm
        } catch (t: Throwable) {
            Log.w(TAG, "drm: MediaDrm indisponible : ${t::class.java.simpleName} ${t.message}")
            null
        }
    }

    private fun securityLevel(drm: MediaDrm): String =
        try {
            drm.getPropertyString("securityLevel")
        } catch (t: Throwable) {
            "?"
        }

    /**
     * Init data soumis au CDM systeme pour construire la demande de cle : soit un PSSH
     * (ou un KID nu) donne au CDM, soit la liste explicite des KID a demander.
     */
    class InitVariant(val label: String, val initData: ByteArray)

    /** Variante simple : un seul KID, tel que declare par le manifeste. */
    fun obtain(drm: MediaDrm, session: ByteArray, keyIdHex: String, licenseUrl: String): Outcome =
        obtain(
            drm, session,
            listOf(InitVariant("kid", initData = hexToBytes(keyIdHex.replace("-", "")))),
            licenseUrl,
        )

    /**
     * Demande + reponse de licence, en essayant plusieurs init data.
     *
     * Le serveur de Free a repondu « invalid_request / failed to parse license request » a la
     * demande construite a partir d'un KID nu (logs tv-native-1010, tv-native-1050). Le parcours
     * Kodi (git/xbmc/xbmc/platform/android/media/drm/MediaDrmCryptoSession.cpp:135) et le
     * parcours Shaka donnent au CDM le PSSH tel quel, pris du manifeste (<cenc:pssh>) : c'est la
     * variante testee en premier ici.
     */
    fun obtain(drm: MediaDrm, session: ByteArray, variants: List<InitVariant>, licenseUrl: String): Outcome {
        val field = SessionBridge.licenseBodyKeys.split(',').firstOrNull { it.isNotBlank() } ?: "licenseRequest"
        var last: Outcome? = null
        val refusals = ArrayList<String>()
        for (variant in variants) {
            ensureServiceCertificate(drm, session, licenseUrl)
            // Deux echanges au maximum, comme dans le WebView : la premiere reponse du serveur
            // peut ne contenir que le certificat de service (log Chromium tv-play-1045 :
            // « CdmEngine::AddKey: service certificate loaded, no key added »), puis le CDM
            // produit une demande signe et le serveur repond avec la cle.
            for (round in 1..2) {
                val request = buildRequest(drm, session, variant, licenseUrl) ?: break
                Log.i(TAG, "licence: demande ${variant.label} (echange $round) construite " +
                    "(${request.data.size} octets, typeRequete=${request.requestType})")
                val attempt = trySend(drm, session, request.data, licenseUrl, field, Base64.NO_WRAP,
                    "${variant.label}/r$round")
                last = attempt
                attempt.error?.let { if (it.startsWith("refus Free")) refusals.add(it) }
                if (attempt.usable) {
                    return attempt
                }
                if (!attempt.provided) {
                    break
                }
            }
        }
        // Le motif rendu doit etre le plus parlant. Mesure du 07/12 sur OCS (162) : la variante
        // PSSH recoit `need_subscription` (le vrai motif) et la variante de secours (KID nu)
        // repond toujours `invalid_request` — rapporter celle-la laisserait le telepectateur
        // chercher une erreur de demande au lieu d'un abonnement qui manque.
        val motif = refusals.firstOrNull { !it.contains("invalid_request") } ?: refusals.firstOrNull()
        val final = last ?: Outcome(0, 0, emptyMap(), "aucune demande exploitable")
        return if (motif == null || motif == final.error) final else
            Outcome(final.httpStatus, final.keyResponseBytes, final.keyStatuses, motif, final.provided)
    }

    private fun buildRequest(drm: MediaDrm, session: ByteArray, variant: InitVariant, licenseUrl: String):
        MediaDrm.KeyRequest? {
        return try {
            drm.getKeyRequest(session, variant.initData, licenseUrl, MediaDrm.KEY_TYPE_STREAMING, null)
        } catch (e: NotProvisionedException) {
            Log.w(TAG, "licence: CDM systeme non provisionne pour ${variant.label} (provisionnement non tente)")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "licence: demande ${variant.label} impossible ${t::class.java.simpleName} ${t.message}")
            null
        }
    }

    /**
     * Certificat de service Widevine, etape que la page fait deja (log Chromium :
     * « CdmEngine::AddKey: service certificate loaded, no key added »). Il est demande au meme
     * serveur de licence, avec les memes en-tetes, puis remis tel quel a la session du CDM.
     * Sans lui, la demande de cle produite par le CDM n'est pas signe et Free repond
     * « invalid_request ».
     */
    private fun ensureServiceCertificate(drm: MediaDrm, session: ByteArray, licenseUrl: String) {
        try {
            // Deux formes testees : init data nul, puis tableau vide (ce que fait
            // inputstream.adaptive dans Kodi pour la demande de certificat).
            val request = try {
                drm.getKeyRequest(session, null, licenseUrl, MediaDrm.KEY_TYPE_STREAMING, null)
            } catch (t: Throwable) {
                Log.w(TAG, "licence: certificat de service (init nul) refuse : " +
                    "${t::class.java.simpleName} ${t.message}")
                drm.getKeyRequest(session, ByteArray(0), licenseUrl, MediaDrm.KEY_TYPE_STREAMING, null)
            }
            Log.i(TAG, "licence: demande de certificat de service construite (${request.data.size} octets)")
            val body = JSONObject().put("licenseRequest",
                Base64.encodeToString(request.data, Base64.NO_WRAP)).toString()
            val answer = NativeHttp.postJson(licenseUrl, body, SessionBridge.requestHeaders())
            if (answer == null || answer.status !in 200..299) {
                Log.w(TAG, "licence: certificat de service indisponible (${answer?.status ?: "aucune reponse"})")
                return
            }
            val parsed = JSONObject(answer.text())
            val nested = parsed.optJSONObject("result") ?: parsed
            val encoded = listOf("license", "licenseResponse", "licence", "certificate", "serviceCertificate")
                .firstNotNullOfOrNull { nested.optString(it).takeIf { value -> value.isNotEmpty() } }
            if (encoded == null) {
                Log.w(TAG, "licence: pas de certificat dans la reponse (champs=" +
                    nested.keys().asSequence().joinToString(",") + ")")
                return
            }
            val provided = drm.provideKeyResponse(session, decodeLicense(encoded))
            Log.i(TAG, "licence: certificat de service remis au CDM " +
                "(${if (provided == null) 0 else provided.size} octets de statut)")
        } catch (t: Throwable) {
            Log.w(TAG, "licence: certificat de service impossible (${t::class.java.simpleName}) : ${t.message}")
        }
    }

    private fun trySend(
        drm: MediaDrm,
        session: ByteArray,
        keyRequest: ByteArray,
        licenseUrl: String,
        field: String,
        flags: Int,
        label: String,
    ): Outcome {
        var httpStatus = 0
        try {
            val body = JSONObject().put(field, Base64.encodeToString(keyRequest, flags)).toString()
            val answer = NativeHttp.postJson(licenseUrl, body, SessionBridge.requestHeaders())
            if (answer == null) {
                return Outcome(0, 0, emptyMap(), "aucune reponse du serveur de licence")
            }
            httpStatus = answer.status

            val parsed = try {
                JSONObject(answer.text())
            } catch (t: Throwable) {
                Log.w(TAG, "licence($label): reponse non JSON ($httpStatus, ${answer.body.size} octets, " +
                    "content-type=${answer.contentType}) : ${answer.text().take(160)}")
                return Outcome(httpStatus, 0, emptyMap(), "reponse non JSON")
            }

            // Corps reel de license.oqee.net (mesure + bundle de la page) :
            //   { "success": true,  "result": { "license": "<base64>" } }
            //   { "success": false, "error":  { "code": "drm_insufficient_security" | "need_subscription" | ... } }
            if (!parsed.optBoolean("success", true)) {
                val error = parsed.optJSONObject("error")
                val code = error?.optString("code").orEmpty().ifEmpty { "code absent" }
                val message = error?.optString("msg").orEmpty().ifEmpty { error?.optString("message").orEmpty() }
                Log.w(TAG, "licence($label): Free refuse ($code${if (message.isEmpty()) "" else " : $message"})")
                return Outcome(httpStatus, 0, emptyMap(), "refus Free ($code)")
            }

            val nested = parsed.optJSONObject("result")
            val container = nested ?: parsed
            val licenseField = listOf("license", "licenseResponse", "licence", "keyResponse")
                .firstOrNull { container.has(it) }
            if (licenseField == null) {
                val message = parsed.optString("message", parsed.optString("error", parsed.optString("msg", "")))
                val fields = parsed.keys().asSequence().joinToString(",") +
                    (if (nested != null) "+result=" + nested.keys().asSequence().joinToString(",") else "")
                Log.w(TAG, "licence($label): pas de champ licence : champs=$fields" +
                    if (message.isEmpty()) "" else " ($message)")
                return Outcome(httpStatus, 0, emptyMap(), if (message.isEmpty()) "pas de champ licence" else message)
            }

            val encoded = container.getString(licenseField)
            val response = decodeLicense(encoded)
            Log.i(TAG, "licence($label): champ licence recu (${encoded.length} caracteres) via $licenseField")

            val status = drm.provideKeyResponse(session, response)
            Log.i(TAG, "licence($label): reponse fournie au CDM " +
                "(${if (status == null) 0 else status.size} octets de statut, blob recu ${response.size} o)")

            val statuses = drm.queryKeyStatus(session) ?: emptyMap()
            for ((key, value) in statuses) {
                Log.i(TAG, "licence($label): etat de cle $key -> $value")
            }
            if (statuses.isEmpty()) {
                Log.i(TAG, "licence($label): aucun etat de cle : reponse probablement un " +
                    "certificat de service, une seconde demande devrait etre signee")
            }
            return Outcome(httpStatus, response.size, statuses, null, provided = true)
        } catch (e: DeniedByServerException) {
            Log.w(TAG, "licence($label): serveur de licence FREE refuse : ${e.message}")
            return Outcome(httpStatus, 0, emptyMap(), "serveur refuse : ${e.message}")
        } catch (t: Throwable) {
            Log.w(TAG, "licence($label): echec ${t::class.java.simpleName} ${t.message}")
            return Outcome(httpStatus, 0, emptyMap(), "${t::class.java.simpleName} ${t.message}")
        }
    }

    /** Le serveur peut repondre en base64 classique ou en base64url : les deux sont acceptes. */
    private fun decodeLicense(encoded: String): ByteArray {
        for (flags in listOf(Base64.DEFAULT, Base64.URL_SAFE or Base64.NO_WRAP, Base64.NO_WRAP)) {
            try {
                return Base64.decode(encoded, flags)
            } catch (_: Throwable) {
            }
        }
        return Base64.decode(encoded.replace('-', '+').replace('_', '/').trimEnd('='), Base64.DEFAULT)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filter { it.isLetterOrDigit() }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16).toByte()
        }
        return out
    }

    fun toHex(bytes: ByteArray?): String {
        if (bytes == null) {
            return "(nul)"
        }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
