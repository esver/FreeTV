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
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.util.TypedValue
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Ecran du mini-lecteur DASH natif (MediaDrm du systeme + decodeur H.264 securise).
 *
 * Lance par adb :
 *   adb -s <tv> shell am start -n local.freetvwebview/.NativePlayerActivity
 * ou depuis l'ecran principal avec la touche "suivant" de la telecommande (apres avoir
 * laisse la page Free charger le direct, ce qui memorise l'URL du manifeste).
 *
 * L'etape en cours est affichee a l'ecran : pas besoin de lire logcat pour suivre.
 */
class NativePlayerActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "FreeTvWebView"

        /** Chaine a lire en direct (identifiant OQEE) : force le manifeste si la page ne l'a pas expose. */
        const val EXTRA_CHANNEL = "channel"
        const val EXTRA_CSD = "csd"
        const val EXTRA_CODEC_CONFIG = "codec_config"
        const val EXTRA_NO_SYNC = "no_sync"
        const val EXTRA_SEGMENTS = "segments"
        const val EXTRA_MAX_HEIGHT = "maxheight"
        const val EXTRA_MAX_RUN = "maxrun"
        const val EXTRA_PTS_ABSOLU = "pts_absolu"
        const val EXTRA_CODEC = "codec"

    /** Direct continu : enchainer les fragments au-dela du premier lot. */
    const val EXTRA_LIVE = "live"

        /** Test de controle : fichier MP4 clair de /data/local/tmp, sans DRM. */
        const val EXTRA_FILE = "file"
        const val EXTRA_NO_SURFACE = "nosurface"
        const val EXTRA_EOS = "eos"
        const val EXTRA_ANNEXB = "annexb"

    /** Style du test clair : pump (notre pompe), extractor, async, player (temoin systeme). */
    const val EXTRA_STYLE = "style"

    /** Decalage de la sortie audio en ms, corrige l'ecart son/image mesure (voir MediaClock). */
    const val EXTRA_AUDIO_OFFSET = "audiooffset"
    /** Retard tolere sur un echantillon audio (ms) et rattrapage automatique pendant le direct. */
    const val EXTRA_AUDIO_LATE = "audiolate"
    const val EXTRA_AUTO_SYNC = "autosync"
    /** Recalage de l'horloge sur le contenu qui demarre. */
    const val EXTRA_REBASE = "rebase"

    /** Retard maximum (ms) avant qu'une image decodee ne soit pas affichee. */
    const val EXTRA_LATE_DROP = "latedrop"

    /** Desactive le saut a l'heure du direct quand la video trainerait derriere l'horloge. */
    const val EXTRA_NO_CATCHUP = "no_catchup"

    /** Mode de synchro : `media` (heure de flux commune) ou `libre` (chaque pompe chez elle). */
    const val EXTRA_SYNC_MODE = "syncmode"

    /** Piste audio imposee (id du manifeste) : --es audioid 463 pour l'audiodescription. */
    const val EXTRA_AUDIO_ID = "audioid"

    /** Bandeau de mesure visible (defaut : oui, c'est le banc de synchro). */
    const val EXTRA_HUD = "hud"

    /** Sous-titres poses sur l'image (pistes stpp sans protection) : desactive par defaut. */
    const val EXTRA_SUBTITLES = "subtitles"

    /** La premiere image attend le son (reglage de banc, voir NativeDashFlow.gateAudio). */
    const val EXTRA_GATE_AUDIO = "gateaudio"

    /** Demarrer a la pointe du direct au lieu du plus ancien fragment charge (reglage de banc). */
    const val EXTRA_FRESH_START = "freshstart"

    /** Nombre d'echantilles places dans les tampons d'entree libres a chaque tour de pompe. */
    const val EXTRA_INPUT_LEAD = "inputlead"

    /** Fragments media que le producteur doit garder d'avance (marge contre les trous reseau). */
    const val EXTRA_LOOK_AHEAD = "lookahead"

    /** Pas du reglage audio a la telecommande (ms par appui). */
    private const val OFFSET_STEP_MS = 40L

    /** Periodicite du bandeau de mesure (suffisante pour lire une mesure, sans couter). */
    private const val HUD_EVERY_MS = 1_500L

    /** La barre d'information s'efface d'elle-meme : l'ecran doit rester entier. */
    private const val INFO_VISIBLE_MS = 6_000L
    private const val PROGRESS_EVERY_MS = 5_000L

    /** Duree d'affichage du bandeau avant qu'il s'efface. */
    private const val STATUS_VISIBLE_MS = 6_000L

    /** Pour le style « hybride » : qui fournit le MediaFormat, qui fournit les octets. */
    const val EXTRA_FORMAT = "format"
    const val EXTRA_SAMPLES = "samples"
    }

    private val started = AtomicBoolean(false)
    private val flowRunning = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    /** Grille du zapping : la region France 3 choisie remplace le flux national du groupe. */
    private val channels by lazy { ChannelMap.listedChannels(this) }
    private lateinit var status: TextView
    private lateinit var hud: TextView
    /** Ligne de sous-titres, posee au bas de l'image. */
    private lateinit var subtitleView: TextView
    private var subtitlePlayer: SubtitlePlayer? = null
    private val subtitleKeep = AtomicBoolean(false)
    @Volatile private var subtitlesOn = false
    private lateinit var infoBar: LinearLayout
    private lateinit var infoLogo: ImageView
    private lateinit var infoTitle: TextView
    private lateinit var infoProgram: TextView
    private lateinit var infoProgress: View
    private var program: Epg.Program? = null
    private lateinit var surfaceView: android.view.SurfaceView
    @Volatile private lateinit var options: NativeDashFlow.Options
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Horloge du flux en cours : le decalage audio se regle sans arreter la lecture. */
    @Volatile private var clock: MediaClock? = null
    // Le bandeau de mesure est reserve au banc : a l'ecran il gene, et la touche Info le rallume.
    private var hudVisible = false

    /** Chaine en cours (nul quand le reglage vient d'un identifiant de manifeste brut). */
    private var channel: ChannelData.Channel? = null

    /** Chaine precedente : la touche « derniere chaine » de la telecommande Sony y ramene. */
    private var previousChannel: ChannelData.Channel? = null
    private var typed = ""

    /** Combien de fois la fenetre de code parental a ete proposee dans ce lecteur. */
    private var parentalAsks = 0
    /** Numero d'appel de la fenetre de code parental (startActivityForResult). */
    private val requestParentalCode = 41
    /** Deux propositions suffisent : au-dela, le refus doit rester a l'ecran. */
    private val maxParentalAsks = 2
    private var typedAt = 0L

    /** Reglages lus depuis adb (voir NativeDashFlow.Options pour le role de chacun). */
    private fun readOptions(): NativeDashFlow.Options {
        val extras = intent
        val requested = extras.getStringExtra(EXTRA_CHANNEL).orEmpty()
        if (requested.isNotEmpty()) {
            // Nom ("m6"), numero TNT ("6") ou identifiant de manifeste ("613") : le nom est resolu
            // depuis la table embarquee, les identifiants passent tels quels.
            val resolved = ChannelMap.withRegion(this, ChannelMap.resolve(requested))
            channel = resolved
            SessionBridge.manifestUrl = if (resolved != null) ChannelMap.manifestUrlOf(resolved)
                else "https://api-proxad.oqee.net/playlist/v1/live/$requested/1/live.mpd"
            Log.i(TAG, "lecteur: manifeste force pour " +
                (resolved?.describe() ?: "l'identifiant $requested") +
                " (${android.net.Uri.parse(SessionBridge.manifestUrl).host})")
        }
        val built = NativeDashFlow.Options(
            csdMode = extras.getStringExtra(EXTRA_CSD) ?: "startcodes",
            annexBSamples = extras.getBooleanExtra(EXTRA_ANNEXB, false),
            codecConfig = extras.getBooleanExtra(EXTRA_CODEC_CONFIG, false),
            startAtSync = !extras.getBooleanExtra(EXTRA_NO_SYNC, false),
            segments = extras.getIntExtra(EXTRA_SEGMENTS, 3).coerceIn(1, 12),
            maxHeight = extras.getIntExtra(EXTRA_MAX_HEIGHT, 720).coerceIn(144, 1080),
            // Sans `--ei maxrun` : aucune limite. Le banc de mesure en reclame une pour borner
            // son essai ; l'ecran, lui, ne reclame rien.
            maxRunMs = extras.getIntExtra(EXTRA_MAX_RUN, 0).let { demande ->
                if (demande <= 0) 0L else demande.toLong().coerceIn(5_000, 14_400_000)
            },
            absolutePts = extras.getBooleanExtra(EXTRA_PTS_ABSOLU, false),
            codecName = extras.getStringExtra(EXTRA_CODEC) ?: "OMX.MTK.VIDEO.DECODER.AVC.secure",
            live = extras.getBooleanExtra(EXTRA_LIVE, false),
            audioOffsetMs = extras.getIntExtra(EXTRA_AUDIO_OFFSET, 0).toLong(),
            lateDropMs = extras.getIntExtra(EXTRA_LATE_DROP, 250).toLong(),
            catchUp = !extras.getBooleanExtra(EXTRA_NO_CATCHUP, false),
            // 1 = ancienne pompe (une entree par tour) : sert a mesurer l'apport du prechargement.
            inputLead = extras.getIntExtra(EXTRA_INPUT_LEAD, 12).coerceIn(1, 24),
            lookAheadSegments = extras.getIntExtra(EXTRA_LOOK_AHEAD, 3).coerceIn(0, 6),
            audioLateMs = extras.getIntExtra(EXTRA_AUDIO_LATE, 120).coerceIn(0, 1_000).toLong(),
            autoSync = extras.getBooleanExtra(EXTRA_AUTO_SYNC, true),
            clockRebase = extras.getBooleanExtra(EXTRA_REBASE, true),
            gateAudio = extras.getBooleanExtra(EXTRA_GATE_AUDIO, false),
            startFromEdge = extras.getBooleanExtra(EXTRA_FRESH_START, false),
            // Le mode deja memorise sert de point de depart ; un `--es syncmode` passe quand meme.
            syncMode = if (extras.hasExtra(EXTRA_SYNC_MODE))
                MediaClock.modeOf(extras.getStringExtra(EXTRA_SYNC_MODE))
            else SyncStore.modeOf(this),
            // Piste audio memorisee pour cette chaine (touche verte) ; vide = piste principale.
            audioId = if (extras.hasExtra(EXTRA_AUDIO_ID))
                extras.getStringExtra(EXTRA_AUDIO_ID).orEmpty()
            else SyncStore.audioIdOf(this, channel),
        ).let { base ->
            // Idem pour le decalage audio : ce qui a ete regle a l'oreille pour cette chaine
            // est recharge (le banc peut quand meme imposer une valeur depuis adb).
            val remembered = if (extras.hasExtra(EXTRA_AUDIO_OFFSET)) base.audioOffsetMs
            else SyncStore.offsetOf(this, channel)
            if (remembered == base.audioOffsetMs) base else base.withSync(remembered, base.syncMode)
        }
        Log.i(TAG, "lecteur: reglages adb ${built.describe()}")
        return built
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SessionBridge.bindContext(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Le bandeau est pose PAR-DESSUS l'image : l'ecran est entier pour le direct, et le
        // texte s'efface tout seul des qu'il n'a plus d'utilite.
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = android.view.SurfaceView(this)
        status = TextView(this).apply {
            text = "Lecteur DASH natif : preparation"
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(24, 18, 24, 18)
            setBackgroundColor(Color.parseColor("#B0000000"))
        }
        hud = TextView(this).apply {
            visibility = android.view.View.GONE
            setTextColor(Color.parseColor("#CFE3F5"))
            textSize = 13f
            setPadding(18, 10, 18, 10)
            setBackgroundColor(Color.parseColor("#80000000"))
            gravity = android.view.Gravity.END
        }
        subtitleView = TextView(this).apply {
            visibility = android.view.View.GONE
            setTextColor(Color.WHITE)
            textSize = 21f
            gravity = android.view.Gravity.CENTER
            maxLines = 3
            setPadding(28, 10, 28, 10)
            // Pas de bande de fond comme chez Free : un contour sombre rend le texte lisible
            // sur une image claire.
            setShadowLayer(6f, 0f, 0f, Color.parseColor("#E0000000"))
        }
        infoBar = buildInfoBar()
        root.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(infoBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(66), 0, 0) })
        root.addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM))
        // Les pistes TTML de Free placent leurs lignes en bas d'image (region r1 :
        // origin 10%/60%, extent 80%/35%) : au-dessus du bandeau de mesure.
        root.addView(subtitleView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM).apply {
                setMargins(0, 0, 0, dp(34))
            })
        setContentView(root)
        options = readOptions()
        hudVisible = intent.getBooleanExtra(EXTRA_HUD, false)
        subtitlesOn = intent.getBooleanExtra(EXTRA_SUBTITLES, false)
        surfaceView.holder.addCallback(this)
        val current = channel
        memoriserReprise(current)
        showStatus(if (current != null) "${current.number} - ${current.name}"
            else "Lecteur DASH natif\n${options.describe()}")
        showChannelInfo(channel)
        Log.i(TAG, "lecteur: activite ouverte (application " + BuildConfig.VERSION_NAME +
            " build " + BuildConfig.BUILD_STAMP + ", reglages " + options.describe() + ")")
        Log.i(TAG, "synchro: reglages memorises ${SyncStore.summary(this)}")
        mainHandler.postDelayed(hudTick, HUD_EVERY_MS)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!started.compareAndSet(false, true)) {
            return
        }
        val height = holder.surfaceFrame.height().takeIf { it > 0 } ?: 720
        Log.i(TAG, "lecteur: surface ${holder.surfaceFrame.width()}x$height")
        val file = intent.getStringExtra(EXTRA_FILE)
        if (file.isNullOrEmpty()) {
            startFlow()
            return
        }
        val codec = intent.getStringExtra(EXTRA_CODEC) ?: "OMX.MTK.VIDEO.DECODER.AVC"
        val csd = intent.getStringExtra(EXTRA_CSD) ?: "startcodes"
        Thread {
            val style = intent.getStringExtra(EXTRA_STYLE) ?: "pump"
            val count = NativeLocalTest.run(
                holder.surface, file, codec, csd,
                useSurface = !intent.getBooleanExtra(EXTRA_NO_SURFACE, false),
                sendEndOfStream = intent.getBooleanExtra(EXTRA_EOS, true),
                annexBSamples = intent.getBooleanExtra(EXTRA_ANNEXB, false),
                style = style,
                formatSource = intent.getStringExtra(EXTRA_FORMAT) ?: "nous",
                sampleSource = intent.getStringExtra(EXTRA_SAMPLES) ?: "nous",
            ) { message -> showStatus(message) }
            showStatus("Test " + if (style == "player") "$codec / lecteur systeme : $count ms"
                else "Test $file ($codec, csd=$csd, style=$style) : $count images")
        }.start()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    /**
     * L'ecran ne peut plus rien afficher : le flux doit s'arreter la aussi. Sans cela le
     * decodeur securise reste retenu par le cycle precedent et la chaine suivante echoue a
     * s'initialiser (mesure BRAVIA : « Failed to initialize OMX.MTK.VIDEO.DECODER.AVC.secure,
     * error 0xfffffff4 » apres un Retour vers la liste des chaines).
     */
    override fun onStop() {
        super.onStop()
        Log.i(TAG, "lecteur: ecran cache, arret du flux demande")
        stopRequested.set(true)
    }

    override fun onStart() {
        super.onStart()
        // L'ecran revient (retour depuis l'arriere-plan) : le direct repart, un cycle arrete
        // ne doit pas laisser un ecran noir.
        if (started.get() && options.live && !flowRunning.get()) {
            Log.i(TAG, "lecteur: ecran de nouveau visible, relance du direct")
            stopRequested.set(false)
            startFlow()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {}

    override fun onDestroy() {
        super.onDestroy()
        // Comme dans onStop : sans l'ecran, le flux n'a plus rien a rendre, et le decodeur
        // securise doit etre rendu avant la chaine suivante.
        stopRequested.set(true)
        mainHandler.removeCallbacks(hudTick)
        mainHandler.removeCallbacks(progressTick)
        mainHandler.removeCallbacks(hideStatus)
        mainHandler.removeCallbacks(hideInfoBar)
    }

    /** Cycle complet du flux natif sur la surface en place, dans un fil dedie. */
    private fun startFlow() {
        // Fenetre gratuite du plan (Melody 19:00-20:30, Paris Premiere tout decembre...) : le
        // jeton est pose ici, donc aussi au renouvellement suivant — une fenetre qui s'ouvre ou se
        // ferme pendant la lecture est prise en compte au cycle d'apres.
        Log.i(TAG, "promo: " + ServicePlan.appliquer(channel))
        Log.i(TAG, "acces: " + AccountRights.resume())
        val holder = surfaceView.holder
        val height = holder.surfaceFrame.height().takeIf { it > 0 } ?: 720
        Thread {
            flowRunning.set(true)
            // Chaine et preuve de CE cycle, capturees ici. `restartFlow` attend que `flowRunning`
            // retombe pour pointer `channel` sur la chaine zappee : lire `channel` ou
            // `NativeDashFlow.lastLicence` (global) apres coup ecrivait la cle d'une chaine au nom
            // de la suivante — d'ou `licence.ok` garde 44 et 49 (deux CANAL+ jamais licenciees) et
            // 809 presente a la fois dans les clefs accordees et dans les refus (mesure 08/12).
            val chaine = channel
            val preuve = AtomicReference<NativeLicense.Outcome?>(null)
            val prefix = chaine?.number?.let { "$it - " } ?: ""
            try {
                NativeDashFlow.run(holder.surface, height, options,
                    { message -> showStatus(prefix + message) }, stopRequested, preuve) { fresh ->
                    clock = fresh
                    startSubtitles(fresh)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "lecteur: flux interrompu (${t::class.java.simpleName} : ${t.message})")
            } finally {
                stopSubtitles()
                // Toujours pendant que ce cycle est le seul en cours : la preuve est ainsi rattachee
                // a la chaine qu'il a vraiment lue.
                preuveDuCycle(preuve.get(), chaine)
                flowRunning.set(false)
            }
            val licence = preuve.get()

            // Le direct ne doit pas finir quand la fenetre de creneaux annoncee par le manifeste
            // est epuisee : on repart sur un cycle, manifeste et licence rechargés.
            if (NativeDashFlow.lastFailure == NativeDashFlow.Failure.FATAL) {
                // Une CANAL+ refusee n'est pas un « flux interrompu » : le message doit dire que
                // Free ouvre ces chaines dans son lecteur CANAL+ (mesure du 07/12 sur la 44, ou
                // l'ecran ne montrait qu'une licence invalide sans cadenas ni explication).
                val why = if (chaine != null && chaine.canalplus && licence != null && !licence.usable)
                    ChannelAccess.motifCanal(chaine!!)
                else
                    NativeDashFlow.lastFailureMessage.ifEmpty { "Flux interrompu" }
                if (licence?.error.orEmpty().contains("need_parental_code") &&
                    parentalAsks < maxParentalAsks
                ) {
                    // Le code parental qui manque n'est pas une impasse (mesure 801 du 07/12) :
                    // la fenetre de saisie s'ouvre, puis le direct repart sur la meme chaine avec
                    // le jeton X-Fbx-Cat-5-Token. Un jeton deja en place mais refuse est oublie :
                    // Free l'a periime, il vaut mieux le redemander que le relancer en boucle.
                    parentalAsks++
                    if (ParentalAccess.unlocked()) {
                        Log.w(TAG, "lecteur: jeton parental refuse par Free : il sera redemande")
                        ParentalAccess.forget()
                    }
                    Log.i(TAG, "lecteur: code parental demande a l'ecran (tentative $parentalAsks)")
                    mainHandler.post { askParentalCode() }
                } else {
                    // Mesure du 07/12 : Stingray Festival 4K (776) ne publie que du HEVC 4K et OCS (162)
                    // voit sa licence refusee `need_subscription`. Le lecteur repartait toutes les 2 s
                    // dans une boucle infinie sans rien dire. La, le motif reste a l'ecran.
                    Log.w(TAG, "lecteur: aucun relais possible : $why")
                    showBlocked(prefix + why)
                }
            } else if (options.live && !stopRequested.get() && started.get()) {
                Log.w(TAG, "lecteur: direct termine, relance dans 2 s")
                try {
                    Thread.sleep(2_000)
                } catch (_: InterruptedException) {
                }
                if (!stopRequested.get() && started.get()) {
                    startFlow()
                }
            }
        }.apply { name = "oqee-flux"; start() }
    }

    /**
     * Ce que CE cycle d'acquisition apprend aux deux listes d'acces : une cle accordee leve un
     * cadenas que le plan annonce a tort (`SyncStore.licenceOk`), un refus `need_subscription` en
     * pose un (`SyncStore.licenceBloquee`). Un refus sur une chaine `from_canalplus` n'est ni l'un
     * ni l'autre — c'est un flux que Free ne licencie pas ici — il est affiche plus bas, dans la
     * bande d'arret du lecteur.
     *
     * `cible` et `licence` viennent du cycle, jamais de l'etat global : c'est la correction du 08/12
     * (une cle de la 50 rangee sous le nom de la 44, et Prog - qui ramenait sur la 44 que le zapping
     * devait sauter).
     */
    private fun preuveDuCycle(licence: NativeLicense.Outcome?, cible: ChannelData.Channel?) {
        if (licence == null || cible == null) {
            return
        }
        if (licence.usable) {
            SyncStore.rememberLicence(this@NativePlayerActivity, cible)
            // Preuve fraiche, en memoire seule : ChannelAccess cesse de sauter une chaine CANAL+
            // des qu'une cle lui est vraiment accordee (fenetre de promo, abonnement souscrit).
            ChannelAccess.markAccordee(cible)
        } else if (licence.error?.contains("need_subscription") == true) {
            // Seul ce motif pose le cadenas « abonnement requis ». Un refus `need_parental_code`
            // est un code a saisir a l'ecran (ParentalCodeActivity), pas un abonnement ; et un refus
            // passager (securite DRM, reseau, licence periinee en fin de cycle) ne doit pas
            // condamner une chaine qui vient de jouer — mesure du 07/12 : la 801 s'est retrouvee
            // cadenassee apres un cycle pourtant lu en 720p.
            SyncStore.rememberLicenceBloquee(this@NativePlayerActivity, cible)
            if (AccountRights.inclus(cible)) {
                // Free refuse une chaine que ses propres listes annoncent accessible : c'est une
                // divergence a mesurer (pack offert mal signe, jeton de droits perime...), donc le
                // signalement reste dans le journal.
                Log.w(TAG, "acces: divergence — ${cible.number} est dans les droits du compte " +
                    "mais Free repond need_subscription")
            }
        }
    }

    /** Interrompt le cycle en cours puis en relance un autre (relance manuelle, zapping). */
    private fun restartFlow(after: () -> Unit) {
        stopRequested.set(true)
        Thread {
            val until = SystemClock.uptimeMillis() + 12_000L
            while (flowRunning.get() && SystemClock.uptimeMillis() < until) {
                Thread.sleep(100)
            }
            if (flowRunning.get()) {
                Log.w(TAG, "lecteur: flux precedent encore actif apres 12 s : relance abandonnee")
                stopRequested.set(false)
                return@Thread
            }
            stopRequested.set(false)
            after()
        }.apply { name = "oqee-relance"; start() }
    }

    /**
     * « Derniere chaine lue » ne retient qu'une chaine que CE moteur sait ouvrir. La mesure du
     * 08/12 : un zapping sur la 44 (CANAL+, licence refusee 0,5 s plus tard) etait memorise, et le
     * lanceur se rouvrait dessus — curseur, fiche et temoin favori sur une chaine qu'aucun decodeur
     * ne lit. La regle est la meme que le zapping Prog +/- (`ChannelAccess.nonLisible`), et elle
     * evite aussi de reprendre demain une chaine dont l'abonnement aurait entre-temps expire.
     */
    private fun memoriserReprise(cible: ChannelData.Channel?) {
        if (cible == null) {
            return
        }
        if (ChannelAccess.nonLisible(this, cible)) {
            Log.i(TAG, "lecteur: ${cible.describe()} ne sera pas memorisee comme derniere chaine " +
                "(cadenas ferme ou flux CANAL+) : la reprise garde la precedente")
            return
        }
        SyncStore.saveLastChannel(this, cible)
    }

    /**
     * Prog + / Prog - pendant la lecture : la chaine suivante ou precedente que CE compte peut
     * vraiment ouvrir (demande du 07/12). Les chaines a cadenas ferme et les flux CANAL+ (44-49,
     * que `license.oqee.net` ne licencie pas) sont sautes par la meme regle que la grille, donc le
     * zapping ne mene jamais a un refus de licence ; un cadenas OUVERT (fenetre gratuite en cours)
     * n'est pas ferme et ne se saute pas.
     */
    private fun zapNext(delta: Int) {
        val zap = ChannelMap.zapOf(channels, channel, delta) {
            ChannelAccess.nonLisible(this, it)
        } ?: return
        if (zap.sautees > 0) {
            Log.i(TAG, "lecteur: Prog " + (if (delta > 0) "+" else "-") + " " + zap.sautees +
                " chaines non lisibles sautees (cadenas ferme ou flux CANAL+) -> " +
                "${zap.target.describe()}")
        }
        zapTo(zap.target)
    }

    /**
     * Changement de chaine sans quitter l'ecran : le flux en cours est arrete, le manifeste est
     * remplace, un nouveau cycle demarre. Les en-tetes de licence restent ceux de la session Free
     * (ils ne dependent pas de la chaine : verifie sur TF1 et M6, qui n'ont pas les memes cles).
     */
    private fun zapTo(target: ChannelData.Channel) {
        Log.i(TAG, "lecteur: zapping -> ${target.describe()}")
        if (ChannelAccess.canalNonLisible(target)) {
            // Numero tape ou favori : la tentative reste ouverte (une fenetre de promo peut rouvrir
            // la chaine) mais l'ecran sait deja ce qu'il va voir, au lieu du mur laconique du 07/12.
            Log.i(TAG, "lecteur: ${target.number} demandee malgre le drapeau from_canalplus : " +
                "tentative quand meme, le zapping Prog +/- ne l'aurait pas proposee")
            showStatus(ChannelAccess.motifCanal(target))
        }
        previousChannel = channel
        showChannelInfo(target)
        restartFlow {
            channel = target
            memoriserReprise(target)
            SessionBridge.manifestUrl = ChannelMap.manifestUrlOf(target)
            startFlow()
        }
    }

    /**
     * Numero tape a la telecommande : un numero unique demarre la chaine tout de suite ; un
     * numero ambigu (« 1 » peut etre 1, 10, 11...) est verrouille quand la fenetre de saisie
     * est ecoulee, comme sur une telecommande de teleiseur.
     */
    private fun onDigit(digit: Int) {
        val now = SystemClock.uptimeMillis()
        typed = if (now - typedAt > ChannelLauncherActivity.DIGIT_WINDOW_MS) digit.toString() else typed + digit
        typedAt = now
        val matches = ChannelMap.typedMatches(channels, typed)
        val exact = matches.firstOrNull { it.number.toString() == typed }
        mainHandler.removeCallbacks(commitDigit)
        if (exact == null) {
            showStatus(if (matches.isEmpty()) "Aucune chaine en « $typed »"
                else "Chaine « $typed » ? " + matches.joinToString(", ") { it.number.toString() })
            if (matches.isNotEmpty()) {
                mainHandler.postDelayed(commitDigit, ChannelLauncherActivity.DIGIT_WINDOW_MS)
            } else {
                typed = ""
            }
            return
        }
        showStatus("${exact.number} - ${exact.name}")
        if (matches.size == 1) {
            zapTo(exact)
        } else {
            mainHandler.postDelayed(commitDigit, ChannelLauncherActivity.DIGIT_WINDOW_MS)
        }
    }

    /** Fin de saisie : le numero tape est verrouille, meme s'il laissait plusieurs choix. */
    private val commitDigit = object : Runnable {
        override fun run() {
            val digits = typed
            typed = ""
            if (digits.isEmpty()) {
                return
            }
            val target = ChannelMap.typedMatches(channels, digits)
                .firstOrNull { it.number.toString() == digits }
            if (target == null) {
                showStatus("Aucune chaine en « $digits »")
                return
            }
            Log.i(TAG, "lecteur: numero $digits verrouille -> ${target.describe()}")
            zapTo(target)
        }
    }

    /**
     * Bandeau de mesure du banc : mode de synchro, ecart mesure son/image et decalage en cours.
     * Les valeurs viennent de l'horloge du flux (MediaClock), aucune donnee sensible.
     */
    /** Ligne du bandeau : version + mesures de l'horloge + rappel des touches. */
    private fun hudLine(): String {
        val meter = clock?.describe() ?: "horloge non posee"
        return "v${BuildConfig.VERSION_NAME} build ${BuildConfig.BUILD_STAMP}  ·  $meter\n" +
            "<< >> ou Page +/- : decalage audio (+/- $OFFSET_STEP_MS ms)    Menu : mode    Info : bandeau"
    }

    private val hudTick = object : Runnable {
        override fun run() {
            // Rien n'est fabrique quand le bandeau est masque : il couterait pour rien.
            if (hudVisible) {
                hud.text = hudLine()
            }
            hud.visibility = if (hudVisible) android.view.View.VISIBLE else android.view.View.GONE
            mainHandler.postDelayed(this, HUD_EVERY_MS)
        }
    }

    /**
     * Reglage a l'oreille, sans interrompre la lecture : la valeur est memorisee pour la chaine
     * et appliquee tout de suite (silence insere ou echantillons passes par la pompe audio).
     */
    private fun nudgeAudioOffset(deltaMs: Long) {
        val value = options.audioOffsetMs + deltaMs
        options = options.withSync(value, options.syncMode)
        SyncStore.saveOffset(this, channel, value)
        clock?.setAudioOffset(value)
        clock?.requestAudioShift(deltaMs)
        // Le reglage a l'oreille devient la visee de l'asservissement : sans cela la correction
        // automatique annulerait ce réglage en quelques secondes (MediaClock.labialTargetMs).
        clock?.noteManualShift(deltaMs)
        val sign = if (deltaMs > 0) "+" else "-"
        showStatus("Decalage audio $value ms ($sign$OFFSET_STEP_MS ms)")
    }

    /**
     * Touche verte : fait tourner les pistes audio declarees par le manifeste (principale,
     * sans langue, audiodescription). Le choix est memorise par chaine, comme le decalage audio.
     *
     * Relance obligatoire : la pompe audio est choisie a l'ouverture du manifeste, un changement
     * de piste en cours de direct laisserait l'ancienne piste en place.
     */
    private fun cycleAudioTrack() {
        val tracks = NativeDashFlow.lastAudioTracks
        if (tracks.isEmpty()) {
            showStatus("Pistes audio inconnues : le manifeste n'a pas encore été lu")
            return
        }
        if (tracks.size < 2) {
            showStatus("Une seule piste audio sur cette chaîne (${tracks.first().label()})")
            return
        }
        val currentId = NativeDashFlow.lastAudioTrack?.id ?: options.audioId
        val index = tracks.indexOfFirst { it.id == currentId }
        val next = tracks[(index + 1) % tracks.size]
        options = options.withSync(options.audioOffsetMs, options.syncMode, next.id)
        SyncStore.saveAudioId(this, channel, next.id)
        Log.i(TAG, "audio: piste suivante demandee ${next.id} (${next.label()}) sur " +
            tracks.joinToString(", ") { "${it.id} ${it.label()}" })
        showStatus("Piste audio ${next.label()} (${next.id}) · " +
            "${tracks.size} pistes sur cette chaîne : relance du direct")
        restartFlow { startFlow() }
    }

    /** Touche jaune : l'emission en cours et la suivante, comme la fiche de l'application Free. */
    private fun showProgramInfo() {
        val shown = channel
        if (shown == null) {
            showStatus("Chaîne inconnue : pas de programme à afficher")
            return
        }
        showStatus("Programme en cours de recherche…")
        Epg.requestPair(shown) { current, next ->
            if (current == null && next == null) {
                Log.i(TAG, "programme: l'EPG n'a rien repondu pour ${shown.describe()}")
                showStatus("Programmation indisponible pour ${shown.name}")
                return@requestPair
            }
            val line = buildString {
                append(shown.number).append(" ").append(shown.name)
                if (current != null) {
                    append("  ·  en cours : ").append(current.title)
                    append(" (").append(current.hours()).append(")")
                }
                if (next != null) {
                    append("  ·  ensuite : ").append(next.title)
                    append(" à ").append(next.startHour())
                }
            }
            Log.i(TAG, "programme: $line")
            showStatus(line)
        }
    }

    /**
     * Touche bleue : les reglages qui font que l'image et le son sont alignes, a l'ecran.
     *
     * Elle ne change rien volontairement : basculer le mode de synchro par accident remettrait
     * le direct en retard de plusieurs centaines de millisecondes (le mode est memorise).
     * Le reglage fin reste Page + / Page - (±40 ms) et Menu (mode de synchro, banc).
     */
    private fun showSyncSettings() {
        val track = NativeDashFlow.lastAudioTrack
        val trackLabel = track?.label() ?: if (options.audioId.isEmpty()) "automatique" else options.audioId
        val line = "Synchro ${options.syncMode} · decalage ${options.audioOffsetMs} ms · " +
            "son $trackLabel · avance ${options.lookAheadSegments} fragments · " +
            "entrees ${options.inputLead}"
        Log.i(TAG, "reglages: $line (regulage : Page +/- 40 ms, Menu mode de synchro)")
        showStatus(line)
    }

    /**
     * Touche rouge : afficher ou masquer les sous-titres.
     *
     * Les pistes de texte des manifestes Free (codes stpp = TTML) ne portent AUCUNE protection :
     * leur lecture ne demande aucune licence (mesure hors TV : IA/tools/stpp.py, 41 fragments de
     * TF1 relus). L'affichage reste desactive par defaut pour ne rien changer au direct valide.
     */
    private fun toggleSubtitles() {
        val tracks = NativeDashFlow.lastTextTracks
        if (tracks.isEmpty()) {
            showStatus("Aucune piste de sous-titres annoncee par cette chaîne")
            return
        }
        subtitlesOn = !subtitlesOn
        if (subtitlesOn) {
            clock?.let { startSubtitles(it) }
            val detail = tracks.joinToString(", ") { "${it.id} ${it.label()}" }
            Log.i(TAG, "sous-titres: affiches sur ${tracks.size} piste(s) non chiffee(s) [$detail]")
            showStatus("Sous-titres affichés ($detail)")
        } else {
            stopSubtitles()
            Log.i(TAG, "sous-titres: masques")
            showStatus("Sous-titres masques")
        }
    }

    /**
     * Fil de lecture des sous-titres, lance des que l'horloge du direct existe : les pistes de
     * texte ne sont connues qu'apres le manifeste, et l'affichage attend de toute facon l'heure
     * du flux. Relance a chaque cycle (zapping, reprise).
     */
    private fun startSubtitles(clockNow: MediaClock) {
        if (!subtitlesOn || subtitlePlayer != null) {
            return
        }
        val player = SubtitlePlayer(
            candidates = { NativeDashFlow.lastTextTracks },
            clock = clockNow,
            keepGoing = subtitleKeep,
        ) { line -> runOnUiThread { showSubtitleLine(line) } }
        subtitleKeep.set(true)
        subtitlePlayer = player
        player.start()
    }

    private fun stopSubtitles() {
        subtitleKeep.set(false)
        subtitlePlayer?.stop()
        subtitlePlayer = null
    }

    private fun showSubtitleLine(line: String?) {
        if (line == null) {
            subtitleView.text = ""
            subtitleView.visibility = android.view.View.GONE
            return
        }
        subtitleView.text = line
        subtitleView.visibility = android.view.View.VISIBLE
    }

    /** Bascule media <-> libre : le banc compare les deux sur la meme chaine. */
    private fun cycleSyncMode() {
        val mode = if (options.syncMode == MediaClock.MODE_MEDIA) MediaClock.MODE_FREE
            else MediaClock.MODE_MEDIA
        options = options.withSync(options.audioOffsetMs, mode)
        SyncStore.saveMode(this, mode)
        showStatus("Synchro $mode : relance du direct")
        restartFlow { startFlow() }
    }

    /**
     * Barre d'information du direct, dans la presentation de Free : logo de la chaine, numero,
     * nom, titre de l'emission en cours (EPG public) et barre de progression dans l'emission.
     */
    private fun buildInfoBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#A0000000"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        infoLogo = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bar.addView(infoLogo, LinearLayout.LayoutParams(dp(78), dp(34)))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        infoProgram = TextView(this).apply {
            setTextColor(Color.parseColor("#0FCCCE"))
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        infoProgress = View(this).apply { setBackgroundColor(Color.parseColor("#0FCCCE")) }
        texts.addView(infoTitle)
        texts.addView(infoProgram)
        texts.addView(infoProgress, LinearLayout.LayoutParams(dp(1), dp(3)))
        bar.addView(texts)
        return bar
    }

    /** Remplit la barre (logo + numero + nom) et relance la mesure EPG de cette chaine. */
    private fun showChannelInfo(target: ChannelData.Channel?) {
        val shown = target ?: channel
        channel = shown
        ChannelLogos.apply(this, infoLogo, shown)
        infoTitle.text = if (shown == null) "Direct a la demande" else "${shown.number} · ${shown.name}"
        infoBar.animate().cancel()
        infoBar.alpha = 1f
        mainHandler.removeCallbacks(hideInfoBar)
        mainHandler.postDelayed(hideInfoBar, INFO_VISIBLE_MS)
        program = null
        infoProgram.text = ""
        if (shown == null) {
            return
        }
        Epg.requestPair(shown) { current, next ->
            // Un zapping a pu changer de chaine pendant l'appel : ignorer le retard.
            if (isFinishing || channel?.number != shown.number) {
                return@requestPair
            }
            program = current
            infoProgram.text = when {
                current != null && next != null ->
                    "${current.title}  ${current.hours()}   \u00b7   bientot : ${next.title}"
                current != null -> "${current.title}  ${current.hours()}"
                next != null -> "bientot : ${next.title}  (${next.hours()})"
                else -> ""
            }
            progressTick.run()
        }
    }

    /** Barre de progression dans l'emission : recalculee toutes les 5 s (pas plus utile). */
    private val progressTick = object : Runnable {
        override fun run() {
            val active = program
            val width = (infoProgress.parent as? View)?.width ?: 0
            if (active != null && width > 0) {
                val filled = (width * active.progress(System.currentTimeMillis() / 1000L)).toInt()
                val params = infoProgress.layoutParams as LinearLayout.LayoutParams
                params.width = filled
                infoProgress.layoutParams = params
                infoProgress.requestLayout()
            }
            mainHandler.postDelayed(this, PROGRESS_EVERY_MS)
        }
    }

    private val hideInfoBar = Runnable { infoBar.animate().alpha(0f).setDuration(1_200L).start() }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(),
            resources.displayMetrics).toInt()

    /**
     * Fenetre de saisie du code parental. Une seule demande par chaine : une fois le code
     * accepte, le jeton reste en place jusqu'a la fermeture de l'application (la saisie n'est
     * donc plus jamais reclamee pendant la session, comme chez Free).
     */
    private fun askParentalCode() {
        val target = channel
        val label = if (target == null) "" else target.number.toString() + " " + target.name
        startActivityForResult(
            Intent(this, ParentalCodeActivity::class.java)
                .putExtra(ParentalCodeActivity.EXTRA_CHANNEL, label), requestParentalCode)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != requestParentalCode) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        if (resultCode == RESULT_OK) {
            Log.i(TAG, "lecteur: deverrouillage parental en place, reprise du direct")
            parentalAsks = 0
            showStatus("Chaine deverrouillee")
            restartFlow { startFlow() }
        } else {
            Log.i(TAG, "lecteur: code parental non saisi, le direct reste ferme")
            showBlocked(ParentalCodeActivity.REFUS_SANS_SAISIE)
        }
    }

    /** Bandeau : reapparait a chaque information, s'efface apres quelques secondes. */
    private fun showStatus(message: String) {
        mainHandler.post {
            status.text = message
            status.animate().cancel()
            status.alpha = 1f
            mainHandler.removeCallbacks(hideStatus)
            mainHandler.postDelayed(hideStatus, STATUS_VISIBLE_MS)
        }
    }

    private val hideStatus = Runnable { status.animate().alpha(0f).setDuration(900L).start() }

    /**
     * Message qui reste a l'ecran : le lecteur ne relance plus, le telepectateur doit savoir
     * pourquoi et quoi faire (retour = liste des chaines, un numero = autre chaine).
     */
    private fun showBlocked(message: String) {
        mainHandler.post {
            status.text = message + "\n(retour : liste des chaines · un numero : une autre chaine)"
            status.animate().cancel()
            status.alpha = 1f
            mainHandler.removeCallbacks(hideStatus)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.onKeyDown(keyCode, event)
        }
        val digit = keyCode - KeyEvent.KEYCODE_0
        if (digit in 0..9) {
            onDigit(digit)
            return true
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> { zapNext(1); true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { zapNext(-1); true }
            // Trois ecritures possibles du reglage du son : les touches media (>> 90 / << 89),
            // les touches « +/- », et Page + / Page -. Les telecommandes tactiles Sony
            // (RMT-TX100D, table /system/usr/keylayout/TPRC.kl) n'ont ni << ni >> : Page + / -
            // sont les seules touches supplementaires qu'elles livrent vraiment.
            // (KEYCODE_MEDIA_SKIP_FORWARD/BACKWARD existent mais seulement a partir d'API 26.)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_PLUS,
            KeyEvent.KEYCODE_FORWARD, KeyEvent.KEYCODE_PAGE_UP ->
                { nudgeAudioOffset(OFFSET_STEP_MS); true }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_PAGE_DOWN ->
                { nudgeAudioOffset(-OFFSET_STEP_MS); true }
            // Les touches « Menu »/« Options » relevees dans /system/usr/keylayout/SONY_TV_REMOTE.kl
            // (MEDIA_TOP_MENU, TV_CONTENTS_MENU, TV_MEDIA_CONTEXT_MENU) : aucune ne s'appelle MENU.
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_MEDIA_TOP_MENU,
            KeyEvent.KEYCODE_TV_CONTENTS_MENU, KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU ->
                { cycleSyncMode(); true }
            // Les quatre touches couleur de la telecommande (mesure : PROG_RED = 183,
            // PROG_GREEN = 184, PROG_YELLOW = 185, PROG_BLUE = 186 sur la RMT-TX100D) :
            // bleu = reglage de synchro (comme Menu), vert = piste audio, jaune = programme,
            // rouge = sous-titres.
            KeyEvent.KEYCODE_PROG_BLUE -> { showSyncSettings(); true }
            // `Piste audio` (222) et `Sous-titres` (175) sont declarees dans les tables .kl de la
            // TV : les telecommandes qui les livrent font la meme chose que la verte et la rouge.
            KeyEvent.KEYCODE_PROG_GREEN, KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK ->
                { cycleAudioTrack(); true }
            KeyEvent.KEYCODE_PROG_YELLOW -> { showProgramInfo(); true }
            KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_CAPTIONS -> { toggleSubtitles(); true }
            // L'etoile retrouve le raccourci du lanceur : la chaine regardee rejoint les favoris.
            KeyEvent.KEYCODE_STAR -> {
                val added = SyncStore.toggleFavorite(this, channel)
                showStatus(if (added) "\u2605 ${channel?.number ?: ""} ajoute aux favoris"
                    else "\u2605 ${channel?.number ?: ""} retire des favoris")
                true
            }
            // La touche « ? » de la RMT-TX100D (KEYCODE_TV_TELETEXT, mesuree) sert de « details » :
            // elle rallume le bandeau de mesure, comme Info.
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_HELP, KeyEvent.KEYCODE_TV_TELETEXT -> {
                hudVisible = !hudVisible
                // Applique tout de suite : sans cela le bandeau ne disparaitrait qu'au tick
                // suivant (jusqu'a 1,5 s plus tard), ce qui le laisse a l'ecran quand on le masque.
                hud.text = hudLine()
                hud.visibility = if (hudVisible) android.view.View.VISIBLE else android.view.View.GONE
                Log.i(TAG, "lecteur: bandeau de mesure ${if (hudVisible) "affiche" else "masque"}")
                showStatus(if (hudVisible) "Bandeau de mesure affiche" else "Bandeau de mesure masque")
                true
            }
            // La touche « retour arriere » de certaines telecommandes Sony : on rejoue la chaine
            // lue juste avant, sans repasser par l'ecran des chaines.
            KeyEvent.KEYCODE_LAST_CHANNEL -> {
                val back = previousChannel
                if (back == null) {
                    showStatus("Aucune chaine precedente")
                } else {
                    zapTo(back)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> {
                // Relance un cycle complet (les segments du direct ont change entre-temps).
                Log.i(TAG, "lecteur: relance demandee")
                restartFlow { startFlow() }
                true
            }
            else -> {
                // Ce que la telecommande envoie vraiment pendant le direct : la liste sert a
                // cabler les touches du modele de l'utilisateur au lieu de les deviner.
                Log.i(TAG, "lecteur: touche ${KeyEvent.keyCodeToString(keyCode)} non utilisee " +
                    "(code $keyCode, scan ${event.scanCode}, source ${event.source})")
                super.onKeyDown(keyCode, event)
            }
        }
    }
}
