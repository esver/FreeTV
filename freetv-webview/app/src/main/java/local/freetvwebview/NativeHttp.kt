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

import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Client HTTPS native, utilise par la voie native (MediaDrm du systeme + MediaCodec).
 *
 * Il existe parce que le contournement TLS accepte par l'utilisateur ne s'applique qu'aux
 * chargements passes par le WebViewClient : un fetch lance depuis le JavaScript retombe sur
 * ERR_CERT_AUTHORITY_INVALID (-202) (logs tv-licence-0928/0933/0936). La voie native possede
 * donc sa propre connexion HTTPS, avec son propre magasin de confiance (TrustAnchors).
 *
 * Garde-fous :
 *  - seuls les domaines de Free sont joints (allowlist), y compris apres une redirection ;
 *  - la chaine du certificat est validee contre les racines du systeme plus la racine
 *    publique Let's Encrypt embarquee : rien n'est accepte sans validation ;
 *  - la verification du nom d'hote reste celle par defaut ;
 *  - aucune valeur sensible (jeton, cookie) n'est journalisee.
 */
object NativeHttp {

    private const val TAG = "FreeTvWebView"

    private val ALLOWED_HOST_SUFFIXES =
        listOf("tv.free.fr", "free.fr", "oqee.net", "proxad.net", "freebox-adnet.info")

    /** Taille maximale acceptee (un segment media depasse rarement 1 Mo ici). */
    private const val MAX_BYTES = 24L * 1024 * 1024

    class Response(val status: Int, val body: ByteArray, val finalUrl: String, val contentType: String) {
        fun text(): String = String(body, Charsets.UTF_8)
    }

    fun allowedHost(raw: String?): Boolean {
        val host = Uri.parse(raw).host ?: return false
        return ALLOWED_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }
    }

    fun get(url: String, extraHeaders: Map<String, String> = emptyMap()): Response? =
        exchange(url, "GET", null, null, extraHeaders)

    fun postJson(url: String, jsonBody: String, extraHeaders: Map<String, String> = emptyMap()): Response? =
        exchange(url, "POST", jsonBody.toByteArray(Charsets.UTF_8), "application/json", extraHeaders)

    private fun exchange(url: String, method: String, body: ByteArray?, contentType: String?,
                         extraHeaders: Map<String, String>): Response? {
        if (!allowedHost(url)) {
            Log.w(TAG, "http: domaine hors allowlist, requete refusee (${Uri.parse(url).host})")
            return null
        }
        var conn: HttpURLConnection? = null
        // Le corps est lu en entier : sans disconnect(), la connexion HTTPS est rendue au pool
        // et le fragment suivant economise un handshake TLS (poignee chiffee payee sur un
        // materiel de 2015, a chaque fragment de 3,2 s dans la version precedente).
        var reusable = false
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", if (url.endsWith(".mpd")) "application/dash+xml,*/*" else "*/*")
                setRequestProperty("User-Agent", "FreeTvWebView/1 (Android TV)")
                for ((name, value) in extraHeaders) {
                    if (name.equals("User-Agent", true) || name.equals("Cookie", true) ||
                        name.equals("Content-Length", true) || name.equals("Host", true)) {
                        continue
                    }
                    setRequestProperty(name, value)
                }
                val cookies = SessionBridge.cookiesFor(url)
                if (cookies.isNotEmpty()) {
                    setRequestProperty("Cookie", cookies)
                }
                if (contentType != null) {
                    setRequestProperty("Content-Type", contentType)
                }
            }

            if (conn is HttpsURLConnection) {
                val app = SessionBridge.appContext
                if (app != null) {
                    TrustAnchors.context(app)?.let { conn.sslSocketFactory = it.socketFactory }
                } else {
                    Log.w(TAG, "http: application non initialisee : validation systeme seule")
                }
            }

            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
            }

            // Une redirection a-t-elle change de domaine ? Le controle est refait sur l'URL finale.
            val finalUrl = conn.url.toString()
            if (!allowedHost(finalUrl)) {
                Log.w(TAG, "http: redirection vers un domaine refuse (${Uri.parse(finalUrl).host}) : abandon")
                return null
            }

            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val data = readAll(stream)
            Log.i(TAG, "http: $method $status ${Uri.parse(finalUrl).host}${pathOf(finalUrl)} -> ${data?.size ?: 0} octets")
            if (data == null) {
                return null
            }
            reusable = method == "GET" && status in 200..299
            return Response(status, data, finalUrl, conn.contentType.orEmpty())
        } catch (t: Throwable) {
            Log.w(TAG, "http: echec $method ${Uri.parse(url).host} : ${t::class.java.simpleName} ${t.message}")
            return null
        } finally {
            if (!reusable) {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readAll(input: InputStream?): ByteArray? {
        if (input == null) {
            return null
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) {
                    break
                }
                if (out.size() + read > MAX_BYTES) {
                    Log.w(TAG, "http: reponse trop volumineuse, abandon")
                    return null
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun pathOf(url: String): String {
        val path = Uri.parse(url).path.orEmpty()
        return if (path.length > 48) path.take(48) + "..." else path
    }
}
