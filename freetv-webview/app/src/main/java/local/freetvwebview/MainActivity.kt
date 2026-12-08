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

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Coquille Android TV autour de la page web officielle.
 *
 * Principe : la page de Free reste inchangée. C'est elle qui gère la connexion,
 * les licences et le lecteur. L'appli ne fait que :
 *  - afficher la page en plein écran,
 *  - autoriser la lecture protégée (EME / Widevine) pour les domaines de Free,
 *  - gérer la télécommande (retour, touches média),
 *  - journaliser la console JavaScript pour le diagnostic (adb logcat).
 */
class MainActivity : Activity() {

    companion object {
        private const val TAG = "FreeTvWebView"
        private const val START_URL = "https://tv.free.fr/home"
        private const val START_HOST = "https://tv.free.fr"

        /** --es url https://tv.free.fr/channel/<id>/play : ouvrir un direct sans telecommande. */
        private const val EXTRA_URL = "url"

        /** --ez native true : enchaine sur le lecteur natif des que la session de licence est capturee. */
        private const val EXTRA_NATIVE = "native"

        /** --ez accept_tls true : le consentement TLS de la session est accorde des le depart. */
        private const val EXTRA_ACCEPT_TLS = "accept_tls"

        /** --es channel m6 (ou 6, ou 613) : ouvre le direct de cette chaine sans telecommande. */
        private const val EXTRA_CHANNEL = "channel"

        /** --ez channels true : journalise la liste des chaines (id -> nom) et stoppe la. */
        private const val EXTRA_CHANNELS = "channels"

        /** --es region FR-E : region France 3 memorisee (codes du plan, voir ChannelData.REGIONS). */
        private const val EXTRA_REGION = "region"

        /** --ez probe true : teste la licence avec le CDM du systeme des que la session est capturee. */

        /** --ez launcher true/false : liste des chaines du direct (defaut : oui si rien n'est demande). */
        private const val EXTRA_LAUNCHER = "launcher"
        private const val EXTRA_PROBE = "probe"
        /** Sonde les points d'entree du compte (packs, abonnements) apres la session. */
        private const val EXTRA_PROBE_ACCOUNT = "probeaccount"
        /**
         * --es parentalcode 1234 : change le code parental Free contre le jeton
         * `X-Fbx-Cat-5-Token` (contenus marques `adult: true` dans le plan, mesure du 07/12
         * sur la 801). Ni le code ni le jeton ne sont ecrits sur le disque ni journalises.
         */
        private const val EXTRA_PARENTAL_CODE = "parentalcode"

        /**
         * Cadence de surveillance de la session de licence, et plafond d'essais.
         * Mesure au lancement par l'icone (application 40) : les en-tetes de licence tombent
         * entre 8 et 20 s. A 4 s par essai le point de controle suivant arrivait trop tard et
         * l'ecran restait noir sans raison visible.
         */
        /**
         * Filet de securite sur l'ecran d'attente. Il est surtout retire dans onStop(), au
         * moment ou la grille (ou le direct) recouvre vraiment la page Free : le retrait
         * minuted laissait voir < 1 s le lecteur de la page et son gros bouton « play »
         * (mesure de l'utilisateur sur l'application 42).
         */
        private const val KEEP_COVER_MS = 3_000L

        private const val SESSION_POLL_MS = 1_200L
        private const val MAX_SESSION_ATTEMPTS = 40

        /**
         * Mesure du 07/12 sur la 801 (code parental demande) : cette page ne declenche AUCUNE
         * requete de licence, donc aucune tete de licence n'est captee et la licence native part
         * sans Authorization (refus « unauthorized » au lieu de « need_parental_code »).
         * Apres ce nombre d'essais sans la moindre tete, on recharge une chaine en clair : les
         * tetes sont les memes pour toutes les chaines (mesure identique en mode lanceur).
         */
        private const val WARMUP_HEADER_ATTEMPTS = 6
        private const val MAX_HEADER_WARMUPS = 1

        /** Domaines autorisés à utiliser la lecture protégée (Widevine). */
        private val DRM_ALLOWED_HOST_SUFFIXES = listOf("free.fr", "oqee.net")

        /**
         * Hôtes pour lesquels l'utilisateur peut demander à ignorer une erreur de certificat.
         *
         * Cette TV n'a aucune racine Let's Encrypt (seule trace : DST Root CA X3, expirée le
         * 30/09/2021) et /system est en lecture seule : aucun site TLS récent ne peut s'afficher
         * sans accord explicite. Le contournement est opt-in, hôte par hôte, redemandé à chaque
         * session, et journalisé. Il ne touche ni à l'authentification Free ni aux DRM.
         */
        private val SSL_ALLOWED_HOST_SUFFIXES =
            listOf("tv.free.fr", "free.fr", "oqee.net", "proxad.net", "freebox-adnet.info")

        /** Sonde de diagnostic (codecs / MSE / EME) : le temps de l'analyse. */
        private const val PROBE_ENABLED = true

        private const val CERT_WARNING_HTML = """
            <html><body style="background:#181818;color:#fff;font-family:sans-serif;
            display:flex;align-items:center;justify-content:center;height:100vh;margin:0">
            <div style="max-width:1000px"><h1>Connexion non vérifiable</h1>
            <p style="color:#ffb74d">Le certificat de <b>__HOST__</b> n'a pas pu être validé :
            cette TV ne connaît pas les autorités Let's Encrypt utilisées par Free
            (sa seule racine apparentée, DST Root CA X3, a expiré le 30/09/2021).</p>
            <p>Charger quand même expose à une interception sur votre réseau local.
            Appuyez sur <b>OK</b> pour accepter pendant cette session, ou <b>Retour</b> pour annuler.</p>
            <pre style="color:#888;font-size:13px">__DETAIL__</pre>
            </div></body></html>
        """

        private const val ERROR_HTML = """
            <html><body style="background:#181818;color:#fff;font-family:sans-serif;
            display:flex;align-items:center;justify-content:center;height:100vh;margin:0">
            <div style="text-align:center"><h1>Impossible de charger tv.free.fr</h1>
            <p>Vérifiez la connexion réseau, puis appuyez sur OK pour réessayer.</p></div>
            </body></html>
        """

        private const val JS_TOGGLE =
            "(function(){var v=document.querySelector('video');if(v){if(v.paused){v.play();}else{v.pause();}}})();"
        private const val JS_PLAY =
            "(function(){var v=document.querySelector('video');if(v){v.play();}})();"
        private const val JS_PAUSE =
            "(function(){var v=document.querySelector('video');if(v){v.pause();}})();"
    }

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var showingError = false

    /** Hôtes réellement chargés sans validation de certificat (journalisés). */
    private val trustedSslHosts = mutableSetOf<String>()

    /**
     * Hôtes dont la chaîne a été validée par l'application (détail journalisé, aucun jeton) :
     * le WebView peut charger sans renoncer à la validation, voir TrustAnchors.verifies.
     */
    private val verifiedHosts = HashMap<String, String>()

    /** Hôtes dont la chaîne a été refusée par l'application : l'avertissement reste nécessaire. */
    private val rejectedHosts = mutableSetOf<String>()

    /** Une seule file de vérification : les poignées de main TLS sont sérialisées et bornées. */
    private val tlsVerifyThread = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "oqee-tls-check").apply { isDaemon = true }
    }

    /** Acceptation unique par session, demandée à l'utilisateur (page d'avertissement). */
    private var sslTrustAcceptedForSession = false
    private var showingCertWarning = false
    private var pendingUrl: String? = null
    private var mainFrameHost: String? = null
    private var documentScriptInstalled = false

    private var startUrl = START_URL
    private var nativeAfterSession = false
    private var logChannelIndex = false
    private var probeLicense = false

    /** true = sonder les points d'entree du compte apres la session (banc). */
    private var probeAccount = false
    private val sessionHandler = Handler(Looper.getMainLooper())
    private var sessionAttempts = 0

    /** L'activite est detruite : plus aucune reponse TLS ne doit toucher la WebView. */
    private var stopped = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SessionBridge.bindContext(this)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(root)

        // Ecran d'attente des l'ouverture (logo Free TV, progression, secondes ecoulees) : la
        // page de Free met plusieurs secondes a chauffer la session, et l'utilisateur ne doit
        // pas rester devant un ecran noir sans savoir ce qui se passe.
        loading.show(root, "Connexion à tv.free.fr")
        loading.setDetail("Préparation de la session Free TV")

        // Débogage : chrome://inspect depuis un PC (build debug uniquement).
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            // User-agent laissé par défaut : on ne se fait pas passer pour un autre appareil.
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        Log.i(TAG, "WebView système : ${WebViewCompatUtil.version()}")
        NativeDrmProbe.logCapabilities()
        Log.i(TAG, "Features utiles : DOCUMENT_START_SCRIPT=" +
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme
                // On reste dans l'appli pour http(s), on bloque tout le reste (intent:, market:, ...).
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                Log.i(TAG, "Chargement : $url")
                if (url.startsWith("http")) {
                    mainFrameHost = Uri.parse(url).host
                }
                // Repli si DOCUMENT_START_SCRIPT n'est pas disponible : injection après
                // le début de page, moins fiable (le lecteur a parfois déjà démarré).
                if (PROBE_ENABLED && !documentScriptInstalled) {
                    view.evaluateJavascript(CompatScript.js() + ProbeScript.JS, null)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                Log.w(TAG, "Erreur ressource : ${error.errorCode} ${error.description} sur ${request.url}")
                if (request.isForMainFrame) {
                    showingError = true
                    loading.hide("erreur de chargement")
                    view.loadDataWithBaseURL(null, ERROR_HTML, "text/html", "utf-8", null)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                // Mode navigation pure (ni grille, ni lecteur natif demandes) : la page est
                // affichable, l'ecran d'attente n'a plus de raison de rester pose.
                if (sessionAttempts == 0 && !showingCertWarning && !showingError) {
                    loading.hide("page chargee")
                }
            }

            // Sur API 24 c'est cette version dépréciée qui est appelée pour certains échecs.
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onReceivedError(view: WebView, errorCode: Int, description: String, failingUrl: String) {
                Log.w(TAG, "Erreur de chargement : $errorCode $description sur $failingUrl")
                if (failingUrl == view.originalUrl || failingUrl == START_URL) {
                    showingError = true
                    loading.hide("erreur de chargement")
                    view.loadDataWithBaseURL(null, ERROR_HTML, "text/html", "utf-8", null)
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                val host = Uri.parse(error.url ?: view.url ?: "").host.orEmpty()
                val inList = SSL_ALLOWED_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }
                val mainFrame = host == (mainFrameHost ?: Uri.parse(START_URL).host)
                when {
                    !inList -> {
                        Log.w(TAG, "Certificat refusé (hors liste d'hôtes) pour $host : ${error.primaryError}")
                        handler.cancel()
                    }
                    verifiedHosts[host] != null -> {
                        Log.i(TAG, "TLS : $host déjà validé par l'application (${verifiedHosts[host]})")
                        handler.proceed()
                    }
                    host in rejectedHosts -> {
                        Log.w(TAG, "TLS : $host déjà refusé par l'application : chargement coupe")
                        handler.cancel()
                    }
                    host in trustedSslHosts -> {
                        Log.w(TAG, "TLS : validation du certificat désactivée pour $host (déjà accepté)")
                        handler.proceed()
                    }
                    sslTrustAcceptedForSession -> {
                        trustedSslHosts += host
                        Log.w(TAG, "TLS : validation du certificat désactivée pour $host " +
                            "(accepté par l'utilisateur pour cette session)")
                        handler.proceed()
                    }
                    else -> verifyChainThenDecide(host, handler, error, mainFrame)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {

            // Lecture protégée (EME / Widevine) : uniquement pour les domaines de Free.
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val host = request.origin.host.orEmpty()
                    val hostOk = DRM_ALLOWED_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }
                    val wanted = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
                    if (hostOk && wanted.isNotEmpty()) {
                        request.grant(wanted.toTypedArray())
                    } else {
                        request.deny()
                    }
                }
            }

            // Vidéo plein écran demandée par la page.
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                webView.visibility = View.GONE
                root.addView(
                    view,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
            }

            override fun onHideCustomView() {
                val view = customView ?: return
                root.removeView(view)
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                webView.visibility = View.VISIBLE
                webView.requestFocus()
            }

            // Journal JS dans logcat : adb logcat -s FreeTvWebView:*
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                Log.d(TAG, "[console ${msg.messageLevel()}] ${msg.message()} (${msg.sourceId()}:${msg.lineNumber()})")
                return true
            }
        }

        if (PROBE_ENABLED && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, CompatScript.js() + ProbeScript.JS, setOf("https://tv.free.fr"))
            documentScriptInstalled = true
            Log.i(TAG, "Sonde installée via DOCUMENT_START_SCRIPT")
        } else if (PROBE_ENABLED) {
            Log.w(TAG, "DOCUMENT_START_SCRIPT indisponible : la sonde sera injectée à onPageStarted")
        }

        val channel = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()
        // La demande peut etre un nom ("m6"), un numero TNT ("6") ou deja un identifiant :
        // la page tv.free.fr veut l'identifiant de chaine, le lecteur natif celui du manifeste.
        val resolved = ChannelMap.resolve(channel)
        if (resolved != null) {
            Log.i(TAG, "chaines: « $channel » -> ${resolved.describe()}")
        }
        requestedChannel = resolved?.direct ?: channel
        val pageId = resolved?.oqee ?: channel
        startUrl = intent.getStringExtra(EXTRA_URL).orEmpty().ifEmpty {
            intent.data?.toString().orEmpty().takeIf { it.startsWith("https://") }
                ?: if (pageId.isNotEmpty()) "$START_HOST/channel/$pageId/play" else START_URL
        }
        logChannelIndex = intent.getBooleanExtra(EXTRA_CHANNELS, false)
        intent.getStringExtra(EXTRA_REGION)?.takeIf { it.isNotEmpty() }?.let { code ->
            SyncStore.saveRegion(this, code)
            Log.i(TAG, "chaines: region $code demandee par le banc")
        }
        // Sans demande precise (icone de l'application sur la TV) : on chauffera la session avec
        // le direct d'une chaine, puis la liste des chaines prend la main.
        launcherMode = intent.getBooleanExtra(EXTRA_LAUNCHER,
            requestedChannel.isEmpty() && startUrl == START_URL)
        if (launcherMode && startUrl == START_URL) {
            val warmup = ChannelData.CHANNELS.minByOrNull { it.number }
            if (warmup != null) {
                startUrl = "$START_HOST/channel/${warmup.oqee}/play"
                Log.i(TAG, "launcher: echauffement de session sur ${warmup.describe()} " +
                    "(les en-tetes de licence sont les memes pour toutes les chaines)")
            }
        }
        parentalCode = intent.getStringExtra(EXTRA_PARENTAL_CODE).orEmpty()
        if (parentalCode.isNotEmpty()) {
            Log.i(TAG, "parental: code demande par le banc (" + parentalCode.length + " caracteres, " +
                "valeur jamais journalisee) : le jeton sera demande une fois la session prete")
        }
        probeLicense = intent.getBooleanExtra(EXTRA_PROBE, false)
        probeAccount = intent.getBooleanExtra(EXTRA_PROBE_ACCOUNT, false)
        nativeAfterSession = intent.getBooleanExtra(EXTRA_NATIVE, false)
        if (intent.getBooleanExtra(EXTRA_ACCEPT_TLS, false)) {
            sslTrustAcceptedForSession = true
            SessionBridge.grantConsent("option adb accept_tls")
            Log.w(TAG, "TLS : consentement accorde des le demarrage par l'option adb accept_tls " +
                "(hotes autorises uniquement, pour cette session : exposition possible a une " +
                "interception sur le réseau local)")
        }
        mainFrameHost = Uri.parse(startUrl).host

        // Les fenetres gratuites du plan (jeton X-Fbx-Promo-Token) sont relues a chaque session :
        // le plan est public, mais ses jetons sont resignes (exp a environ sept jours), donc ils
        // ne sont jamais embarques dans l'APK (mesure du 07/12 sur le bundle web).
        ServicePlan.refresh("demarrage de l'application")

        if (savedInstanceState == null) {
            if (startUrl != START_URL) {
                Log.i(TAG, "page demandee : ${Uri.parse(startUrl).host}${Uri.parse(startUrl).path}")
            }
            webView.loadUrl(startUrl)
            if (nativeAfterSession || logChannelIndex || probeLicense || launcherMode) {
                startSessionPoller()
            }
        } else {
            webView.restoreState(savedInstanceState)
        }
        webView.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            // Avertissement certificat : OK = accepter pour la session, Retour = annuler.
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    when {
                        showingCertWarning -> acceptPendingCertificate()
                        showingError -> {
                            showingError = false
                            webView.loadUrl(START_URL)
                        }
                        // L'ecran d'attente est pose : OK ne doit pas partir dans la page Free.
                        // Mesure de l'utilisateur : un appui hasardeux pendant l'ecran noir avait
                        // debloque la grille par chance. Ici la touche est reconnue et journeelee.
                        loading.visible() -> {
                            loading.acknowledge("OK")
                            return true
                        }
                        else -> return super.dispatchKeyEvent(event)
                    }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { webView.evaluateJavascript(JS_TOGGLE, null); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { webView.evaluateJavascript(JS_PLAY, null); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { webView.evaluateJavascript(JS_PAUSE, null); return true }
                // Test de licence native (MediaDrm système L1) : KEY_MEDIA_NEXT sur la télécommande.
                KeyEvent.KEYCODE_MEDIA_NEXT -> { NativeLicenseProbe.run(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Le WebView ne connait que les racines installees sur la TV (aucune racine Let's Encrypt) :
     * on valide la chaine dans l'application pendant que la requete du WebView attend.
     *
     * Si la poignee de main passe (chaîne complete jusqu'a une autorite connue, nom d'hote
     * compris), le chargement continue sans renoncer a la validation : plus besoin de demander
     * un consentement a l'utilisateur a chaque demarrage. Si elle echoue, on revient a
     * l'avertissement affiche a l'ecran, qui reste le seul chemin de contournement.
     */
    private fun verifyChainThenDecide(host: String, handler: SslErrorHandler, error: SslError, mainFrame: Boolean) {
        if (host.isEmpty()) {
            handler.cancel()
            return
        }
        Log.i(TAG, "TLS : verification de $host par l'application (racines de la TV + racine publique embarquee)")
        loading.setDetail("Vérification du certificat de $host")
        tlsVerifyThread.execute {
            val detail = TrustAnchors.verifies(this, host)
            runOnUiThread {
                if (stopped) {
                    handler.cancel()
                    return@runOnUiThread
                }
                if (detail != null) {
                    verifiedHosts[host] = detail
                    Log.i(TAG, "TLS : $host validé par l'application ($detail) : " +
                        "chargement autorisé sans renoncer à la validation")
                    loading.setDetail("Certificat de $host validé ($detail)")
                    handler.proceed()
                } else {
                    rejectedHosts += host
                    if (mainFrame) {
                        showCertificateWarning(host, error)
                    } else {
                        Log.w(TAG, "Certificat refusé pour $host : aucune page acceptée pour l'instant")
                        handler.cancel()
                    }
                }
            }
        }
    }

    /**
     * Va chercher aupres de la page connectee ce dont la voie native a besoin : URL du manifeste,
     * URL du serveur de licence et les en-tetes que Free utilise deja pour cette requete.
     * Les valeurs (jetons) ne sont ni journalisees ni ecrites, seuls leur nombre et leur nom.
     *
     * Le cycle est entierement asynchrone : PageSession.refresh rend sa reponse par rappel, le
     * fil UI n'est jamais mis en attente. Un fil UI bloque toutes les 4 s affame le lecteur (les
     * ajouts aux SourceBuffer tournent sur ce meme fil) et declenchait « WatchDog: Hang detected
     * for process: MainThread ».
     */
    private fun startSessionPoller() {
        sessionAttempts = 0
        headerWarmups = 0
        parentalTried = false
        // La page tv.free.fr sert a chauffer la session de licence, mais elle affiche son propre
        // lecteur (et son gros bouton « play ») pendant quelques secondes : l'ecran d'attente
        // brande la recouvre le temps de recuperer les en-tetes, sans la cacher (elle doit
        // continuer a jouer pour obtenir la licence).
        loading.show(root, "Connexion à tv.free.fr")
        sessionHandler.postDelayed(sessionPollTask, SESSION_POLL_MS)
    }

    /**
     * Fin de l'attente : la grille ou le lecteur natif s'ouvrent juste devant nous.
     *
     * Dans ce cas l'ecran d'attente n'est PAS retire ici : la page Free vient d'etre videe,
     * mais son lecteur laisse a l'ecran son gros bouton « play » pendant le temps de ouverture
     * de l'activite suivante. On le garde pose jusqu'a onStop() (l'activite suivante recouvre
     * vraiment l'ecran), avec KEEP_COVER_MS comme filet de securite.
     */
    private fun retireAttente(sessionPret: Boolean) {
        val reason = if (sessionPret) "session récupérée" else "essai suivant la page"
        if (launcherMode || nativeAfterSession) {
            sessionHandler.postDelayed(coverSafetyTask, KEEP_COVER_MS)
        } else {
            loading.hide(reason)
        }
    }

    /** Etape courante, affichee sous le logo : compteurs uniquement, jamais les jetons. */
    private fun loadingDetail(): String {
        val manifest = if (SessionBridge.manifestUrl.isEmpty()) "manifeste pas encore vu"
            else "manifeste reçu (${Uri.parse(SessionBridge.manifestUrl).host})"
        return "$manifest · ${SessionBridge.licenseHeaders.size} en-tête(s) de licence · " +
            "essai $sessionAttempts · ${loading.elapsedText()}"
    }

    private val sessionPollTask = object : Runnable {
        override fun run() {
            sessionAttempts++
            loading.setDetail(loadingDetail())
            PageSession.refresh(webView) { manifestVu ->
                val ready = manifestVu && SessionBridge.licenseHeaders.isNotEmpty()
                if (!ready && SessionBridge.licenseHeaders.isEmpty() &&
                    sessionAttempts >= WARMUP_HEADER_ATTEMPTS && headerWarmups < MAX_HEADER_WARMUPS
                ) {
                    headerWarmups++
                    val warmup = ChannelData.CHANNELS.filter { !it.adulte && it.oqee.isNotEmpty() }
                        .minByOrNull { it.number }
                    if (warmup != null) {
                        Log.i(TAG, "session: aucune tete de licence apres $sessionAttempts essais " +
                            "-> echauffement sur ${warmup.describe()} (les tetes sont communes a toutes les chaines)")
                        webView.loadUrl("$START_HOST/channel/${warmup.oqee}/play")
                    }
                }
                val finished = ready || sessionAttempts >= MAX_SESSION_ATTEMPTS
                if (!finished) {
                    sessionHandler.postDelayed(this, SESSION_POLL_MS)
                    return@refresh
                }
                if (!ready) {
                    Log.w(TAG, "session de licence incomplete apres $sessionAttempts tentatives " +
                        "(manifeste=${if (SessionBridge.manifestUrl.isEmpty()) "aucun" else "oui"}, " +
                        "entetes=${SessionBridge.licenseHeaders.size}) : le direct n'a peut-etre pas demarre")
                }
                if (parentalCode.isNotEmpty() && !ParentalAccess.unlocked() && !parentalTried) {
                    // Echange fait ici, apres la chauffe de session : le jeton OQEE vient d'etre
                    // installe par la page, sans lui api.oqee.net repondrait « expired_token ».
                    // Mesure du 07/12 18:09 : appelee sur le fil UI, la requete levait une
                    // NetworkOnMainThreadException (le rappel de PageSession revient sur ce fil).
                    // Le debit n'est donc plus lance AVANT la reponse : sans jeton la licence native
                    // tombait « need_parental_code », ce qui etait pris pour un blocage d'abonnement.
                    parentalTried = true
                    Log.i(TAG, "parental: echange du code (fil arriere-plan) : le direct attendra la reponse")
                    loading.setDetail(loadingDetail() + " · deverrouillage parental en cours")
                    Thread({
                        val resultat = ParentalAccess.unlock(parentalCode)
                        Log.i(TAG, "parental: " + resultat)
                        sessionHandler.post { finishSession(ready) }
                    }, "parental-unlock").start()
                    return@refresh
                }
                finishSession(ready)
            }
        }
    }

    /**
     * Session obtenue (ou essais epuises) : la grille ou le lecteur natif prennent la main.
     *
     * Separe du poll parce que le deverrouillage parental se fait sur un fil arriere-plan et
     * revient ici par sessionHandler : le direct ne doit jamais demarrer avant que le jeton
     * X-Fbx-Cat-5-Token soit en place (mesure du 07/12 sur la 801).
     */
    private fun finishSession(ready: Boolean) {
            if (logChannelIndex) {
                ChannelMap.logChannels()
                ChannelIndex.logChannels(listOf("tf1", "france", "m6", "arte", "w9", "serie"))
            }
            if (probeLicense) {
                Log.i(TAG, "probe licence : ${SessionBridge.summary()}")
                NativeLicenseProbe.run()
            }
            if (probeAccount) {
                // Le cadenas de Free depend des packs du compte (mesure 07/12) : cette sonde la
                // fait decouvrir. Elle ne fait que lire et ne journalise aucune valeur sensible.
                Log.i(TAG, "sonde: points d'entree du compte")
                AccountProbe.run()
            }
            if (ready) {
                // Le jeton de droits est deja dans les en-tetes captures par la page : le decodage
                // est local et immediat, la grille affiche donc les cadenas de Free des sa premiere
                // carte. La relecture reseau suit, pour le cas ou l'en-tete aurait periore.
                AccountRights.depuisEntetes("fin de session")
                AccountRights.refresh("session obtenue", force = true)
            }
            retireAttente(ready)
            if (launcherMode) {
                Log.i(TAG, "launcher : ${SessionBridge.summary()}")
                webView.evaluateJavascript(JS_PAUSE, null)
                // La page Free a servi : elle est videe pour que ses decodeurs securises
                // soient rendus avant que le lecteur natif (ou le precedent) les reclame.
                // La WebView est rendue invisible en meme temps : son dernier photogramme
                // et le bouton « play » de la page ne doivent jamais passer a l'ecran.
                webView.visibility = View.INVISIBLE
                webView.loadUrl("about:blank")
                startActivity(Intent(this@MainActivity, ChannelLauncherActivity::class.java))
            }
            if (nativeAfterSession) {
                Log.i(TAG, "voie native : ${SessionBridge.summary()}")
                webView.evaluateJavascript(JS_PAUSE, null)
                webView.visibility = View.INVISIBLE
                // Les reglages du lecteur (csd, segments, chaine...) sont passes tels quels :
                // am start -n .../.MainActivity --es channel 536 --es csd sps --ez native true
                val intent = Intent(this@MainActivity, NativePlayerActivity::class.java)
                this@MainActivity.intent.extras?.let { intent.putExtras(it) }
                if (requestedChannel.isNotEmpty()) {
                    intent.putExtra(NativePlayerActivity.EXTRA_CHANNEL, requestedChannel)
                }
                startActivity(intent)
            }
    }

    /** Chaine demandee par adb, transmise au lecteur natif. */
    private var requestedChannel: String = ""

    /** Code parental demande par adb (vide = rien ne doit etre change), voir EXTRA_PARENTAL_CODE. */
    private var parentalCode: String = ""

    /** L'echange du code parental a-t-il deja ete tente dans cette session ? */
    private var parentalTried = false

    /** Vrai quand la liste des chaines doit prendre la main apres la capture de session. */
    /** Ecran d'attente brande pose sur la page Free pendant la chauffe (voir startSessionPoller). */
    private val loading by lazy { BrandLoading(this) }

    /** Retirait minuté de l'ecran d'attente, annule des que onStop() arrive. */
    private val coverSafetyTask = Runnable { loading.hide("fin de sécurité", animate = false) }
    private var launcherMode = false

    /** Recharges de page faites pour obtenir les tetes de licence (voir sessionPollTask). */
    private var headerWarmups = 0

    private fun showCertificateWarning(host: String, error: SslError) {
        showingCertWarning = true
        // L'avertissement est une page chargee dans la WebView : l'ecran d'attente doit se
        // retirer, sinon l'utilisateur ne voit ni le message ni les touches proposees.
        loading.hide("avertissement certificat")
        pendingUrl = error.url ?: webView.url
        Log.w(TAG, "Certificat non valide pour $host (${error.primaryError}) : avertissement affiché")
        val page = CERT_WARNING_HTML
            .replace("__HOST__", host)
            .replace("__DETAIL__", error.toString())
        webView.loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
    }

    private fun acceptPendingCertificate() {
        val url = pendingUrl ?: START_URL
        sslTrustAcceptedForSession = true
        SessionBridge.grantConsent("accord de l'utilisateur a l'ecran")
        Log.w(TAG, "TLS : l'utilisateur accepte de ne pas valider les certificats des domaines " +
            "autorisés pendant cette session (expose à une interception sur le réseau local)")
        showingCertWarning = false
        pendingUrl = null
        webView.loadUrl(url)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            showingCertWarning -> {
                showingCertWarning = false
                pendingUrl = null
                webView.loadUrl(START_URL)
            }
            customView != null -> customViewCallback?.onCustomViewHidden()   // quitte le plein écran
            webView.canGoBack() -> webView.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
        CookieManager.getInstance().flush()   // conserve la connexion
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // Retour de la grille ou du direct : la page redevient visible.
        webView.visibility = View.VISIBLE
    }

    /**
     * L'activite suivante (grille, direct) recouvre vraiment l'ecran : c'est le bon moment
     * pour retirer l'ecran d'attente, sans fondu et sans laisser passer le lecteur de la page.
     */
    override fun onStop() {
        super.onStop()
        sessionHandler.removeCallbacks(coverSafetyTask)
        loading.hide("ecran recouvert par l'activite suivante", animate = false)
    }

    override fun onDestroy() {
        stopped = true
        sessionHandler.removeCallbacksAndMessages(null)
        tlsVerifyThread.shutdownNow()
        root.removeAllViews()
        webView.destroy()
        super.onDestroy()
    }
}
