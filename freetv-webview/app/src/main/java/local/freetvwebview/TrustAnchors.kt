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

import android.content.Context
import android.util.Log
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Magasin de confiance de l'application : racines du systeme + racine publique
 * "ISRG Root X1" de Let's Encrypt, embarquee dans l'APK.
 *
 * Pourquoi : cette TV (Android 7.0, /system en lecture seule) ne connait aucune racine
 * Let's Encrypt ; or les quatre hotes de Free TV (tv.free.fr, api-proxad.oqee.net,
 * license.oqee.net, media.stream.proxad.net) sont tous delivres par Let's Encrypt
 * (chaine mesuree : feuille -> YR1/YR2 -> ISRG Root YR -> ISRG Root X1). Sans ancrage,
 * toute connexion HTTPS echoue en ERR_CERT_AUTHORITY_INVALID (-202).
 *
 * Ce n'est pas un contournement : la chaine continue d'etre validee de bout en bout, la
 * verification du nom d'hote reste celle par defaut, et seul un certificat qui descend
 * vraiment de la racine publique est accepte. L'empreinte SHA-256 de la racine embarquee
 * est controlee a chaque utilisation.
 */
object TrustAnchors {

    private const val TAG = "FreeTvWebView"

    /** Empreinte publique de ISRG Root X1 ( annoncee par Let's Encrypt ). */
    private const val ISRG_ROOT_X1_SHA256 =
        "96BCEC06264976F37460779ACF28C5A7CFE8A3C0AAE11A8FFCEE05C0BDDF08C6"

    private const val ASSET = "certs/isrgrootx1.pem"

    @Volatile
    private var cached: SSLContext? = null

    /** Contexte TLS : racines du systeme, plus la racine publique embarquee. */
    fun context(context: Context): SSLContext? {
        cached?.let {
            return it
        }
        synchronized(this) {
            cached?.let {
                return it
            }
            try {
                val delegates = ArrayList<X509TrustManager>()

                // 1) Les autorites deja connues de l'appareil.
                val systemFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                systemFactory.init(null as KeyStore?)
                systemFactory.trustManagers.filterIsInstance<X509TrustManager>().forEach { delegates += it }

                // 2) La racine publique embarquee, seulement si son empreinte est celle attendue.
                val root = loadRoot(context)
                if (root != null && fingerprint(root) == ISRG_ROOT_X1_SHA256) {
                    val store = KeyStore.getInstance(KeyStore.getDefaultType())
                    store.load(null, null)
                    store.setCertificateEntry("isrgrootx1", root)
                    val storeFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    storeFactory.init(store)
                    storeFactory.trustManagers.filterIsInstance<X509TrustManager>().forEach { delegates += it }
                    Log.i(TAG, "tls: racine publique ISRG Root X1 ajoutee comme autorite de confiance " +
                        "(validee par empreinte, expire le ${root.notAfter})")
                } else if (root != null) {
                    Log.e(TAG, "tls: racine embarquee refusee : empreinte ${fingerprint(root)} " +
                        "differente de $ISRG_ROOT_X1_SHA256")
                    return null
                } else {
                    Log.w(TAG, "tls: racine embarquee absente (${ASSET}) : seules les racines du systeme seront acceptees")
                }

                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf<TrustManager>(CompositeTrustManager(delegates)), java.security.SecureRandom())
                cached = sslContext
                return sslContext
            } catch (t: Throwable) {
                Log.e(TAG, "tls: construction du magasin de confiance impossible : ${t::class.java.simpleName} ${t.message}")
                return null
            }
        }
    }

    /**
     * Verifie vraiment la chaine presented par `host` : poignee de sery TLS complete avec le
     * magasin de confiance de l'application (racines du systeme + ISRG Root X1), verification
     * du nom d'hote comprise, telle que la ferait n'importe quel navigateur.
     *
     * Sert au WebView, qui ne connait que les racines de l'appareil : la page de Free est
     * delivree par Let's Encrypt et l'echouerait sans ancrage. Quand cette verification passe,
     * le WebView peut charger la page sans renoncer a la validation : ce n'est pas un
     * contournement demande a l'utilisateur, c'est la meme chaine validee par l'application.
     *
     * Retourne une description (nombre de certificats, expiration) ou null si la chaine est
     * refusee. Appel depuis un fil dedie : il ouvre une connexion reseau.
     */
    fun verifies(context: Context, host: String): String? {
        val sslContext = context(context) ?: return null
        return try {
            val connection = java.net.URL("https://$host/").openConnection()
                as javax.net.ssl.HttpsURLConnection
            connection.sslSocketFactory = sslContext.socketFactory
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            connection.connect()
            val chain = connection.serverCertificates
            connection.disconnect()
            val leaf = chain.firstOrNull() as? X509Certificate
            val format = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.FRANCE)
            val expiry = leaf?.notAfter?.let { format.format(it) } ?: "?"
            "${chain.size} certificat(s), expire le $expiry"
        } catch (t: Throwable) {
            Log.w(TAG, "tls: verification de $host refusee : ${t::class.java.simpleName} ${t.message}")
            null
        }
    }

    private fun loadRoot(context: Context): X509Certificate? {
        return try {
            context.assets.open(ASSET).use { stream ->
                CertificateFactory.getInstance("X.509").generateCertificate(stream) as? X509Certificate
            }
        } catch (t: Throwable) {
            Log.w(TAG, "tls: lecture de ${ASSET} impossible : ${t::class.java.simpleName}")
            null
        }
    }

    private fun fingerprint(cert: X509Certificate): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString("") { "%02X".format(it) }
    }

    /** Valide la chaine contre chaque magasin mis bout a bout (systeme, puis racine embarquee). */
    private class CompositeTrustManager(private val delegates: List<X509TrustManager>) : X509TrustManager {

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            var lastError: CertificateException? = null
            for (delegate in delegates) {
                try {
                    delegate.checkServerTrusted(chain, authType)
                    return
                } catch (e: CertificateException) {
                    lastError = e
                }
            }
            throw lastError ?: CertificateException("aucune autorite de confiance disponible")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("authentification par certificat client non utilisee")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            delegates.flatMap { it.acceptedIssuers.toList() }.toTypedArray()
    }
}
