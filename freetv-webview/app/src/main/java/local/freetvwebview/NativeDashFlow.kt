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
import android.media.MediaCrypto
import android.media.MediaDrm
import android.media.MediaFormat
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Petit lecteur DASH natif : manifeste -> segments -> licence Widevine du systeme ->
 * MediaCodec H.264 securise -> SurfaceView.
 *
 * C'est le chemin qu'empruntent Kodi et inputstream.adaptive, et le seul que cette TV sait
 * offrir (mesure : les decodeurs OMX.MTK...secure ne sont visibles que depuis une application
 * native, pas depuis le WebView). Le contenu reste chiffre jusqu'au decodeur materiel :
 * aucune cle n'est lue, aucun flux n'est ecrit en clair, rien n'est enregistre.
 *
 * Etapes :
 *  1. manifeste DASH (URL memorisee depuis la page connectee, sinon URL de direct publique) ;
 *  2. choix d'une representation H.264 qui tient a l'ecran (HEVC/AV1 ecartes : l'appareil ne
 *     les negocie pas) ;
 *  3. licence demande au serveur de Free avec le MediaDrm du systeme (niveau L1) ;
 *  4. segment d'initialisation + 3 segments media (chiffres, conserves en memoire) ;
 *  5. decodage sur le decodeur .secure avec la session DRM.
 */
object NativeDashFlow {

    private const val TAG = "FreeTvWebView"
    private val WIDEVINE: UUID = NativeLicense.WIDEVINE

    /** Direct de demonstration, utilise seulement si la page n'a pas expose son manifeste. */
    private const val DEMO_MANIFEST = "https://api-proxad.oqee.net/playlist/v1/live/612/1/live.mpd"

    /**
     * Duree maximale d'un cycle de decodage. 0 = aucune limite : le direct se termine quand le flux
     * tarit ou quand l'ecran le demande (zapping, retour). Une valeur positive ne sert qu'au banc de
     * mesure, qui la reclame explicitement par `--ei maxrun`. La licence de direct, elle, est
     * renouvelee pendant le cycle (voir le fil oqee-licence) : elle n'a jamais impose de limite.
     */
    private const val MAX_RUN_MS = 0L

    private const val SEGMENTS = 3
    private const val MAX_HEIGHT = 720

    /**
     * Attente entre deux rechargements du manifeste quand aucun creneau plus recent n'existe,
     * aussi plafond du sommeil quand la reserve de la pompe est videe (telecharger des que le
     * creneau parait plutot qu'a son echeance). Le lecteur web fait la meme chose avec
     * `updateIntervalSeconds: 1` pendant que `bufferingGoal` n'est pas atteint.
     */
    private const val LIVE_WAIT_MS = 700L
    private const val MAX_LIVE_WAITS = 25

    /** Attente maximale du son quand gateaudio est demande (le direct ne doit pas plafonner). */
    private const val GATE_AUDIO_MS = 4_000L

    /** Attente maximale d'une image quand son heure du direct est passee (trou du direct). */
    private const val MAX_IMAGE_STALL_MS = 6_000L
    /** Au-dela de cette attente on le journalise : le direct a laisse du contenu de cote. */
    private const val STALL_LOG_MS = 300L

    /**
     * Silence maximal demande a l'audio pour un trou du direct. L'AudioTrack est petit (~100 ms)
     * et ses ecritures bloquent : la pompe audio ne telecharge pas plus vite que le direct, donc
     * elle ne peut pas rendre plus de contenu que ce tampon devant l'heure du direct. Au-dela,
     * le silence demande n'est plus une compensation mais un retard gratuit.
     */
    private const val MAX_AUDIO_HOLE_COMPENSATE_MS = 200L

    /**
     * Reglages du lecteur, pilotables depuis adb pour comparer les hypotheses sans recompiler :
     *  - csdMode : comment on presente les parametres H.264 au decodeur. Le segment d'init de
     *    Free contient un avcC de 56 octets dont les 4 derniers sont une extension
     *    (chromaInfo/numSPSExt) que certains decodeurs MTK peuvent refuser en csd-0 ;
     *  - codecConfig : envoie aussi un tampon BUFFER_FLAG_CODEC_CONFIG (SPS+PPS en Annex-B),
     *    exigence de certaines variantes materielles pour un decodeur securise ;
     *  - startAtSync : ne demarrer la pompe qu'a la premiere image synchrone declaree par trun ;
     *  - absolutePts : PTS calcules sans retirer la base du tfdt (test seulement) ;
     *  - codecName : decodeur impose (par defaut le decodeur materiel securise MTK) ;
     *  - annexBSamples : separateurs de NAL reecrits en start codes 00 00 00 01.
     *    Mesure sur cette TV (banc clair sans DRM, log tv-banc-annexb-startcodes) : en AVCC le
     *    decodeur MTK n'affiche pas une seule image (150 envoyees, 0 rendue) quel que soit le
     *    csd ; avec csd-0/csd-1 a start codes ET echantillons a start codes, 150/150 images.
     *    C'est donc le reglage par defaut, verifie aussi en DRM (log tv-tf1-annexb).
     */
    data class Options(
        val csdMode: String = "startcodes",
        val codecConfig: Boolean = false,
        val startAtSync: Boolean = true,
        val segments: Int = SEGMENTS,
        val maxHeight: Int = MAX_HEIGHT,
        val maxRunMs: Long = MAX_RUN_MS,
        val absolutePts: Boolean = false,
        val codecName: String = "OMX.MTK.VIDEO.DECODER.AVC.secure",
        /** Reecrit les separateurs de NAL en start codes (00 00 00 01) avant envoi au decodeur. */
        val annexBSamples: Boolean = true,
        /** Direct continu : enchainer les fragments au lieu de s'arreter apres `segments`.
        L'audio reste pour l'instant limite au premier lot. */
        val live: Boolean = false,
        /** Decalage applique a la sortie audio (ms) : corrige la latence propre de l'AudioTrack. */
        val audioOffsetMs: Long = 0,
        /** Au-dela de ce retard (ms), une image decodee n'est pas affichee : le direct garde l'heure. */
        val lateDropMs: Long = 250,
        /** Retard durable : sauter au fragment le plus recent plutot que trainer derriere l'horloge. */
        val catchUp: Boolean = true,
        /** Echantillons places dans les tampons d'entree libres avant d'attendre l'heure
        d'affichage. A 1 on retrouve l'ancienne pompe (une entree puis une sortie par tour). */
        val inputLead: Int = 12,
        /** Fragments media que le producteur doit garder d'avance dans la file du decodeur. */
        val lookAheadSegments: Int = 3,
        /**
         * Synchro son/image : `media` (defaut) les deux pompes suivent la meme heure de flux ;
         * `libre` l'audio se cale sur son premier echantillon, comme avant le correctif. Sert au
         * banc de test : les ecarts attendus en mode libre sont +321 ms (TF1), +678 ms (M6),
         * -1415 ms (France 2) (mesures manifeste + tfdt, voir IA/NOTES-oqee-bravia.md).
         */
        val syncMode: String = MediaClock.MODE_MEDIA,
        /** Retard tolere sur un echantillon audio avant de l'ignorer (ms) : regle l'amorce du son.
        Trop grand, le son demarre en retard et reste derriere l'image ; trop petit, il attend. */
        val audioLateMs: Long = 120,
        /** Rattrapage progressif du son pendant le direct : comble un decalage qui persiste
        apres l'amorce. Echantillon par echantillon, sans couper le direct. */
        val autoSync: Boolean = true,
        /** Recaler l'horloge du direct sur le contenu qui demarre vraiment (voir MediaClock.rebase). */
        val clockRebase: Boolean = true,
        /**
         * Piste audio imposee (id du manifeste) : vide = piste principale choisie par le lecteur.
         * La touche verte de la telecommande la fait tourner ; le choix est memorise par chaine.
         */
        val audioId: String = "",
        /**
         * Ne pas rendre la premiere image avant que le son soit a l'heure du direct.
         * Mesure (IA/tools/amorce.py, logs/fluidite-tf1-entrees12-avance3-0845.log) : l'image
         * demarre 1,0 s apres l'ancre, le son 2,9 s seulement — 1,9 s d'images sans voix et
         * 3 541 ms de son jetees pour rattraper. Desactive par defaut : reglage de banc, a
         * comparer sur la TV (le direct par defaut ne change pas).
         */
        val gateAudio: Boolean = false,
        /**
         * Poser l'ancre du direct sur le fragment le plus recent plutot que sur le plus ancien
         * des `segments` charges. Mesure (IA/tools/latence.py) : l'ancre est posee sur le premier
         * des 4 fragments, soit deja 3 x 3,2 s = 9,6 s derriere le dernier publie, et 12,8 a
         * 15,7 s de latence a l'ecran. A la pointe : ~3 s, mais plus aucune reserve le temps que
         * le producteur publie la suite — a comparer sur la TV (fluidite.sh rend la latence).
         * Desactive par defaut : reglage de banc, le direct habituel ne change pas.
         */
        val startFromEdge: Boolean = false,
    ) {
        /**
         * Reglages revises a l'ecran (decalage audio, mode de synchro, piste audio) sans perdre
         * le reste. `copy` est obligatoire ici : l'appel reconstructeur renumerait 22 arguments
         * a la main, ou un seul decale rend un reglage silencieusement faux.
         */
        fun withSync(offsetMs: Long, mode: String, audio: String = audioId): Options =
            copy(audioOffsetMs = offsetMs, syncMode = mode, audioId = audio)

        fun describe(): String =
            "csd=$csdMode config=$codecConfig sync=$startAtSync segments=$segments " +
                "maxHeight=$maxHeight runMs=" + (if (maxRunMs > 0) "$maxRunMs" else "illimite") +
                " ptsAbsolu=$absolutePts codec=$codecName " +
                "annexb=$annexBSamples direct=$live audioOffset=$audioOffsetMs " +
                "lateDrop=$lateDropMs rattrapage=$catchUp synchro=$syncMode " +
                "entrees=$inputLead avance=$lookAheadSegments audiolate=$audioLateMs " +
                "autosync=$autoSync rebase=$clockRebase gateaudio=$gateAudio " +
                "freshstart=$startFromEdge audio=" +
                (if (audioId.isEmpty()) "automatique" else audioId)
    }

    /**
     * File de lots entre un producteur et un consommateur : un lot = les echantillons d'un
     * fragment media. Sert a la video comme a l'audio. Fermee, elle annonce la fin du direct.
     */
    class BatchFeed<T>(private val capacity: Int = 8) {
        private val queue = java.util.concurrent.LinkedBlockingQueue<List<T>>(capacity)

        @Volatile private var closed = false

        private val servedCount = java.util.concurrent.atomic.AtomicInteger(0)

        /** Echantillons proposes a la file : une mesure de bilan, jamais une regle de lecture. */
        val served: Int get() = servedCount.get()

        fun offer(batch: List<T>): Boolean {
            if (closed || batch.isEmpty()) {
                return false
            }
            return try {
                if (queue.offer(batch, 4, java.util.concurrent.TimeUnit.SECONDS)) {
                    servedCount.addAndGet(batch.size)
                    true
                } else {
                    false
                }
            } catch (e: InterruptedException) {
                false
            }
        }

        /** Nul si rien n'arrive dans le delai (producteur vivant) ou si la file est fermee et vide. */
        fun poll(timeoutMs: Long): List<T>? =
            try {
                queue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                null
            }

        /**
         * Oublie les lots deja en attente, en ne gardant que les `keep` plus recents : apres la
         * recherche du bon en-tete audio, on reprend a l'heure du direct au lieu de debiter le
         * retard accumule pendant les essais.
         */
        fun dropStale(keep: Int) {
            val kept = ArrayList<List<T>>(capacity)
            while (true) {
                val batch = queue.poll() ?: break
                kept += batch
            }
            if (kept.isEmpty()) {
                return
            }
            var dropped = 0
            for (index in 0 until (kept.size - keep).coerceAtLeast(0)) {
                dropped += kept[index].size
            }
            for (batch in kept.drop((kept.size - keep).coerceAtLeast(0))) {
                queue.offer(batch)
            }
            servedCount.addAndGet(-dropped)
        }

        fun close() {
            closed = true
        }

        val pending: Int get() = queue.size
    }

    fun run(surface: Surface, surfaceHeight: Int, status: (String) -> Unit) =
        run(surface, surfaceHeight, Options(), status)

    /**
     * Etat du dernier cycle de flux, lu par l'activite du lecteur pour savoir si elle relance.
     *
     * Mesure du 07/12 sur la BRAVIA : Stingray Festival 4K (776) ne publie qu'une piste HEVC
     * 3840x2160 et OCS (162) voit sa licence refusee `need_subscription`. Dans les deux cas le
     * cycle echouait en une seconde et le lecteur repartait toutes les 2 s dans une boucle sans
     * fin, l'ecran ne disant rien.
     */
    enum class Failure { NONE, RETRY, FATAL }

    /** `FATAL` : rien a relancer. `RETRY` : incident de flux, le cycle suivant peut reussir. */
    @Volatile var lastFailure: Failure = Failure.NONE
        private set

    /** Message lisible affiche a l'ecran quand le cycle s'arrete (vide si tout s'est bien passe). */
    @Volatile var lastFailureMessage: String = ""
        private set

    /** Resultat de la derniere demande de licence (nul si aucune demande n'a ete faite). */
    @Volatile var lastLicence: NativeLicense.Outcome? = null
        private set

    /**
     * Pistes audio du dernier manifeste lu, dans l'ordre propose a la telecommande : la touche
     * verte les fait tourner. Vide tant qu'un direct n'a ete lance.
     */
    @Volatile var lastAudioTracks: List<Mpd.Representation> = emptyList()
        private set

    /** Piste audio reellement retenue au dernier direct (sert a la touche verte). */
    @Volatile var lastAudioTrack: Mpd.Representation? = null
        private set

    /** Pistes de sous-titres du dernier manifeste lu (non encore lues : voir IA/NOTES). */
    @Volatile var lastTextTracks: List<Mpd.Representation> = emptyList()
        private set

    /**
     * Piste audio retenue dans le manifeste : l'id demande s'il existe, sinon la piste
     * principale declaree en langue reelle (jamais l'audiodescription, jamais la piste « und »).
     */
    private fun chooseAudioTrack(all: List<Mpd.Representation>, wantedId: String): Mpd.Representation? {
        if (wantedId.isNotEmpty()) {
            val chosen = all.firstOrNull { it.id == wantedId }
            if (chosen != null) {
                Log.i(TAG, "lecteur: piste audio demandee $wantedId (${chosen.label()}) retenue")
                return chosen
            }
            Log.w(TAG, "lecteur: piste audio $wantedId absente du manifeste " +
                "(" + all.joinToString(", ") { it.id } + ") : repli sur la piste principale")
        }
        return all.firstOrNull { !it.isDescriptionTrack && it.hasDeclaredLanguage }
            ?: all.firstOrNull { !it.isDescriptionTrack }
            ?: all.firstOrNull()
    }

    /**
     * Cycle complet du direct, du manifeste au dernier ecran rendu (voir les etapes numerotees
     * dans le corps : manifeste, piste, licence, amorce, fils, decodage, bilan).
     *
     * `stopRequested` est mis a true par l'ecran pour interrompre le direct (changement de chaine,
     * sortie) : les producteurs s'arretent, les files se ferment, le flux rend la main.
     * `onClock` est appele des que l'horloge existe : l'ecran peut y regler le decalage audio en
     * direct sans attendre la fin du direct.
     */
    fun run(
        surface: Surface, surfaceHeight: Int, options: Options, status: (String) -> Unit,
        stopRequested: AtomicBoolean = AtomicBoolean(false),
        preuve: AtomicReference<NativeLicense.Outcome?>? = null,
        onClock: ((MediaClock) -> Unit)? = null,
    ) {
        lastFailure = Failure.RETRY
        lastFailureMessage = ""
        lastLicence = null
        preuve?.set(null)
        Log.i(TAG, "lecteur: ===== flux DASH natif =====")
        Log.i(TAG, "lecteur: reglages ${options.describe()}")
        Log.i(TAG, "lecteur: session=${SessionBridge.summary()}")
        var drm: MediaDrm? = null
        var session: ByteArray? = null
        val audioRunning = AtomicBoolean(false)
        var audioThread: Thread? = null
        var audioProducer: Thread? = null
        var audioReport: NativeAudio.Summary? = null
        var audioFeedRef: BatchFeed<Fmp4.Sample>? = null
        var stopWatcher: Thread? = null

        /** Arrete proprement le fil audio et recupere son bilan (le fil peut encoder plusieurs
        hypotheses de csd-0 : on lui laisse le temps de les essayer). */
        fun awaitAudio(): NativeAudio.Summary? {
            audioRunning.set(false)
            val thread = audioThread ?: return audioReport
            try {
                thread.join(30_000)
            } catch (_: Throwable) {
            }
            if (thread.isAlive) {
                Log.w(TAG, "lecteur: fil audio toujours vivant apres 30 s")
                thread.interrupt()
            }
            return audioReport
        }

        try {
            // 1. Manifeste
            val manifestUrl = SessionBridge.manifestUrl.ifEmpty { DEMO_MANIFEST }
            status("1/5 manifeste (${android.net.Uri.parse(manifestUrl).host})")
            val manifest = NativeHttp.get(manifestUrl, SessionBridge.requestHeaders())
            if (manifest == null || manifest.status !in 200..299) {
                Log.w(TAG, "lecteur: manifeste indisponible (${manifest?.status ?: "aucune reponse"})")
                status("Echec : manifeste indisponible")
                return
            }
            val xml = manifest.text()
            Log.i(TAG, "lecteur: manifeste recu (${xml.length} caracteres)")

            // 2. Representation video
            val representations = Mpd.videoRepresentations(xml)
            val video = Mpd.pickVideo(representations, minOf(surfaceHeight, options.maxHeight))
            if (video == null) {
                Log.w(TAG, "lecteur: aucune representation H.264 exploitable (hauteur ecran $surfaceHeight)")
                lastFailure = Failure.FATAL
                val declarees = Mpd.lastVideoDeclared
                lastFailureMessage = if (declarees.isEmpty()) "Manifeste sans piste video"
                    else "Flux " + declarees.joinToString(", ") { "${it.codecs} ${it.width}x${it.height}" } +
                        " : aucun H.264 lisible sur ce teleiseur"
                status("Echec : pas de piste H.264 exploitable")
                return
            }
            Log.i(TAG, "lecteur: retenue : ${video.describe()}")
            status("2/5 video ${video.width}x${video.height} @${video.bandwidth / 1000}k")

            val times = video.segmentTimes
            if (times.isEmpty()) {
                Log.w(TAG, "lecteur: SegmentTimeline vide")
                status("Echec : pas de segments dans le manifeste")
                return
            }
            val chosen = times.takeLast(options.segments)
            if (options.segments > Mpd.TIMELINE_KEEP) {
                Log.w(TAG, "lecteur: segments=" + options.segments + " demande plus que la fenetre " +
                    "du manifeste (" + times.size + " creneaux gardes par Mpd) : reglage ignore en partie")
            }

            // 3. Licence
            val kid = video.kidHex
            if (kid == null) {
                Log.w(TAG, "lecteur: aucun cenc:default_KID dans la piste retenue")
                status("Echec : pas d'identifiant de cle")
                return
            }
            drm = NativeLicense.openDrm() ?: return
            val openedSession: ByteArray = try {
                drm.openSession()
            } catch (t: Throwable) {
                Log.w(TAG, "lecteur: session DRM impossible : ${t::class.java.simpleName} ${t.message}")
                status("Echec : session DRM")
                return
            }
            session = openedSession
            status("3/5 licence Widevine (niveau ${securityLevel(drm)})")
            // Init data : le PSSH du manifeste d'abord (parcours Kodi/Shaka), le KID nu en secours
            val variants = ArrayList<NativeLicense.InitVariant>()
            Mpd.widevinePssh(xml)?.let { variants.add(NativeLicense.InitVariant("pssh", it)) }
            // Le PSSH du manifeste ne declare parfois que la cle video : une demande portant
            // toutes les clefs (video + audio) est tentee ensuite, sinon l'audio resterait
            // « requested key has not been loaded ».
            variants.add(NativeLicense.InitVariant("kid", NativeLicense.hexToBytes(kid)))
            val licence = NativeLicense.obtain(drm, openedSession, variants, SessionBridge.licenseUrl)
            lastLicence = licence
            // Copie de ce cycle, lisible meme quand un zapping en a deja lance un autre : `lastLicence`
            // est global, donc la cle d'une chaine risquait d'etre ecrite au nom de la suivante
            // (mesure 08/12 : `licence.ok` contenait 44 et 49, deux CANAL+, et 809 figurait a la fois
            // dans les clefs accordees et dans les refus).
            preuve?.set(licence)
            Log.i(TAG, "lecteur: licence -> ${licence.describe()}")
            if (!licence.usable) {
                val refusal = licence.error.orEmpty()
                if (refusal.startsWith("refus Free")) {
                    // Le serveur dit pourquoi (mesure 07/12) : `need_subscription` pour OCS (162),
                    // `drm_insufficient_security` si l'appareil n'est pas admis. Relancer ne change rien.
                    lastFailure = Failure.FATAL
                    lastFailureMessage = when {
                        refusal.contains("need_subscription") -> "Abonnement requis chez Free pour cette chaine"
                        refusal.contains("need_parental_code") ->
                            "Code parental Free requis pour cette chaine"
                        refusal.contains("drm_insufficient_security") ->
                            "Free refuse ce teleiseur (securite DRM insuffisante)"
                        else -> "Licence refusee par Free : $refusal"
                    }
                }
                status("Licence non utilisable : ${licence.describe()}")
                return
            }
            // Duree de licence mesuree sur OQEE (log tv-tf1-audio) : 777 s. Au-dela le CDM
            // refuse les echantillons chiffres, donc le direct continu doit renouveler avant.
            // L'API multi-clefs de MediaDrm n'existe qu'en API 33 : on renouvelle la session
            // entiere avec la meme demande PSSH.
            val licenceSeconds = licence.keyStatuses.entries
                .firstOrNull { (name, _) -> name.equals("LicenseDurationRemaining", true) }
                ?.value?.toLongOrNull() ?: 0L

            // 4. Segments
            status("4/5 ${options.segments + 1} segments")
            val init = NativeHttp.get(video.initUrl)
            if (init == null || init.status !in 200..299) {
                Log.w(TAG, "lecteur: segment d'initialisation indisponible (${init?.status ?: "aucune reponse"})")
                status("Echec : segment d'initialisation")
                return
            }
            val media = ArrayList<ByteArray>()
            for (time in chosen) {
                val segment = NativeHttp.get(video.segmentUrl(time))
                if (segment == null || segment.status !in 200..299) {
                    Log.w(TAG, "lecteur: segment $time indisponible (${segment?.status ?: "aucune reponse"})")
                    continue
                }
                media += segment.body
            }
            if (media.isEmpty()) {
                Log.w(TAG, "lecteur: aucun segment media recupere")
                status("Echec : segments media")
                return
            }

            val initInfo = Fmp4.parseInit(init.body)
            val track = initInfo.tracks.firstOrNull { it.isVideo } ?: run {
                Log.w(TAG, "lecteur: pas de piste video dans le segment d'initialisation")
                status("Echec : init sans video")
                return
            }
            val samples = Fmp4.readSamples(media, kid, video.frameRate, track.timescale,
                video.segmentDuration)
            if (samples.isEmpty()) {
                Log.w(TAG, "lecteur: aucun echantillon exploitable dans les segments")
                status("Echec : lecture des segments")
                return
            }
            Log.i(TAG, "lecteur: ${samples.size} echantillons, premier IV ${NativeLicense.toHex(samples.first().iv)}")

            // Horloge commune video + audio : les timelines Free n'ont pas la meme origine
            // (678 ms d'ecart mesure sur M6), donc chaque pompe ne peut pas se caler chez elle.
            val clock = MediaClock(options.audioOffsetMs, MediaClock.modeOf(options.syncMode))
            onClock?.invoke(clock)
            val firstUnit = samples.first()
            // Où l'on entre dans le direct : le premier echantillon charge (reglage actuel, qui
            // laisse 3 creneaux de reserve) ou le premier echantillon du creneau le plus recent
            // (freshstart). Les echantillons plus vieux que l'ancre restent decodes — un decodeur
            // ne demarre pas en plein GOP — mais ne sont pas affiches (lateDrop).
            val timelineScale = if (video.timescale > 0) video.timescale else 90_000L
            val newestSlot = chosen.lastOrNull()
            val anchorUnit = if (options.startFromEdge && newestSlot != null) {
                val edgeUnits = newestSlot * anchorScaleOf(samples) / timelineScale
                samples.firstOrNull { it.units >= edgeUnits } ?: samples.last()
            } else {
                firstUnit
            }
            if (options.startFromEdge) {
                Log.i(TAG, "lecteur: ancre a la pointe du direct (creneau " +
                    "${newestSlot ?: 0} retenu sur ${chosen.size} charges, " +
                    "${samples.indexOf(anchorUnit)} echantillons avant l'ancre, " +
                    "${samples.size - samples.indexOf(anchorUnit)} derriere)")
            }
            clock.anchor(clock.mediaUsOf(anchorUnit.units, anchorUnit.timescale))

            // 4 bis. Audio : quelques fragments sont prets d'avance pour la recherche du bon
            // en-tete, puis la pompe audio demarre a l'instant de la pompe video. En direct, un
            // producteur audio alimente la file au meme rythme que celui de la video.
            val sessionRef = openedSession
            // Ou la pompe audio se retrouve reellement a l'heure du direct (voir gateAudio).
            val audioPrimed = AtomicBoolean(false)
            val audioPrimedAt = AtomicLong(0L)
            // Pose le temps de la pompe audio : sans limite de duree, une piste audio qui rend la
            // main laisserait l'image tourner sans son (voir la veille dans la pompe video).
            val audioEnded = AtomicBoolean(false)
            val audioAll = Mpd.audioRepresentations(xml)
            lastAudioTracks = audioAll
            lastTextTracks = Mpd.textRepresentations(xml)
            val audioRep = chooseAudioTrack(audioAll, options.audioId)
            lastAudioTrack = audioRep
            if (audioRep == null) {
                Log.i(TAG, "lecteur: pas de piste audio exploitable dans le manifeste")
            } else {
                val audioInit = NativeHttp.get(audioRep.initUrl)
                val audioInitBytes = audioInit?.body
                if (audioInitBytes == null || audioInit.status !in 200..299) {
                    Log.w(TAG, "lecteur: init audio indisponible (${audioInit?.status ?: "aucune reponse"})")
                } else {
                    val audioTimes = audioRep.segmentTimes
                    val audioTimescale = if (audioRep.timescale > 0) audioRep.timescale else 90_000L
                    val audioFeed = BatchFeed<Fmp4.Sample>()
                    audioFeedRef = audioFeed
                    // Les deux pistes ne decoupent pas leurs fragments au meme instant (TF1
                    // 321 ms, M6 678 ms, France 2 -1 415 ms) : prelever « les N derniers » de
                    // chaque cote decalerait les fenetres de plusieurs secondes. L'audio est
                    // preleve a partir du meme temps de flux que la video.
                    // L'audio se preleve autour de l'ancre reellement posee (identique a
                    // `chosen.first()` tant que freshstart est desactive).
                    val anchorTime = if (options.startFromEdge)
                        anchorUnit.units * timelineScale / anchorUnit.timescale
                    else chosen.firstOrNull()
                    val audioStep = if (audioRep.segmentDuration > 0) audioRep.segmentDuration
                        else 288_000L
                    // Une grille audio decalee ne tombe pas sur les bord de la grille video :
                    // le fragment qui couvre l'ancre commence AVANT elle. Le filtre strict
                    // (it >= ancre) sautait ce fragment et le son demarrait 1,7 s apres l'image.
                    val windowStart = (anchorTime ?: 0L) - audioStep
                    val window = if (anchorTime != null)
                        audioTimes.filter { it >= windowStart &&
                            it < anchorTime + options.segments * audioStep } else emptyList()
                    val seeded = if (window.isNotEmpty()) window
                        else audioTimes.filter { it >= windowStart }
                    val primed = (if (seeded.isNotEmpty()) seeded else audioTimes)
                        .takeLast(options.segments + 1)
                    if (anchorTime != null && primed.firstOrNull() != null) {
                        val scale = if (audioRep.timescale > 0) audioRep.timescale else 90_000L
                        val lead = (primed.first() - anchorTime) * 1_000 / scale
                        Log.i(TAG, "lecteur: fragments audio alignes sur l'image (amorce " +
                            "$lead ms, son " + (if (lead <= 0) "couvrant" else "derriere de") +
                            " l'ancre image, ${primed.size} fragments)"
                        )
                    }
                    var primedSamples = 0
                    for (time in primed) {
                        val segment = NativeHttp.get(audioRep.segmentUrl(time))
                        if (segment == null || segment.status !in 200..299) {
                            Log.w(TAG, "lecteur: fragment audio $time indisponible " +
                                "(${segment?.status ?: "aucune reponse"})")
                            continue
                        }
                        val batch = Fmp4.readSamples(listOf(segment.body), audioRep.kidHex, 0,
                            audioTimescale, audioRep.segmentDuration)
                        if (batch.isEmpty()) {
                            Log.w(TAG, "lecteur: fragment audio $time sans echantillon exploitable")
                            continue
                        }
                        audioFeed.offer(batch)
                        primedSamples += batch.size
                    }
                    // Sans gateaudio l'ancre est recalee tout de suite : comportement regle et
                    // mesure. Avec gateaudio elle sera recalee plus bas, sur le point ou le son
                    // demarre vraiment, pour que l'image demarre en meme temps que lui.
                    if (options.clockRebase && options.live && !options.gateAudio) {
                        clock.rebase(clock.mediaUsOf(anchorUnit.units, anchorUnit.timescale))
                    }
                    if (primedSamples == 0) {
                        Log.w(TAG, "lecteur: aucun echantillon audio charge")
                    } else {
                        status("+ audio ${audioRep.codecs} @${audioRep.bandwidth / 1000}k")
                        audioRunning.set(true)
                        if (options.live) {
                            val lastAudio = primed.lastOrNull() ?: 0L
                            audioProducer = Thread {
                                produceLive(audioRep, manifestUrl, audioTimes, lastAudio,
                                    audioRep.kidHex, audioFeed, audioRunning, options, clock, "audio")
                            }.apply { name = "oqee-audio-direct"; start() }
                        } else {
                            audioFeed.close()
                        }
                        audioThread = Thread {
                            // Mode libre : l'audio ne recoit pas l'horloge commune et se cale sur
                            // son premier echantillon (c'est le comportement qui decale le son de
                            // plusieurs centaines de ms sur TF1 et M6).
                            try {
                                audioReport = NativeAudio.run(
                                    audioRep, audioInitBytes, audioFeed, sessionRef,
                                    audioRunning, options.maxRunMs, options.live,
                                    if (clock.sharedAudio) clock else null, options.audioLateMs,
                                    options.autoSync, audioPrimed, audioPrimedAt,
                                )
                            } finally {
                                // Seulement si le son avait vraiment commence : une chaine dont
                                // aucune piste audio n'est exploitable doit rester regardable en
                                // image, sans relance en boucle.
                                if (audioPrimed.get()) {
                                    audioEnded.set(true)
                                }
                            }
                        }.apply { name = "oqee-audio"; start() }
                        if (options.gateAudio) {
                            gateOnAudio(clock, audioPrimed, audioPrimedAt, anchorUnit, options)
                        }
                    }
                }
            }

            // 5. Decodage securise
            val feed = BatchFeed<Fmp4.Sample>()
            feed.offer(samplesFromAnchor(samples, anchorUnit))
            val liveRunning = AtomicBoolean(true)
            var producer: Thread? = null
            var renewer: Thread? = null
            if (options.live) {
                producer = Thread {
                    produceLive(video, manifestUrl, times, chosen.lastOrNull() ?: 0L, kid, feed,
                        liveRunning, options, clock)
                }.apply { name = "oqee-direct"; start() }
                // La licence de direct vaut ~18 min (mesure : LicenseDurationRemaining=1075) :
                // renouveler trop tot est sans risque (RenewAllowed=True), et un rappel regulier
                // permet enfin de verifier que le renouvellement fonctionne reellement.
                val licenceWaitMs = (if (licenceSeconds > 180) licenceSeconds else 600L) * 1_000L
                val renewAfterMs = minOf(licenceWaitMs - 120_000L, 300_000L).coerceAtLeast(60_000L)
                Log.i(TAG, "direct: licence valable $licenceSeconds s, renouvellement attendu " +
                    "dans $renewAfterMs ms")
                renewer = Thread {
                    try {
                        while (liveRunning.get()) {
                            Thread.sleep(renewAfterMs)
                            if (!liveRunning.get()) {
                                break
                            }
                            var tentative = 0
                            while (liveRunning.get() && tentative < 3) {
                                tentative++
                                val renewed = try {
                                    NativeLicense.obtain(drm, openedSession, variants,
                                        SessionBridge.licenseUrl)
                                } catch (t: Throwable) {
                                    Log.w(TAG, "direct: renouvellement jete " +
                                        "(${t::class.java.simpleName} : ${t.message})")
                                    null
                                }
                                if (renewed != null && renewed.usable) {
                                    Log.i(TAG, "direct: renouvellement licence -> ${renewed.describe()}")
                                    break
                                }
                                Log.w(TAG, "direct: renouvellement refuse (tentative $tentative) : " +
                                    (renewed?.describe() ?: "aucune reponse"))
                                Thread.sleep(20_000)
                            }
                        }
                    } catch (e: InterruptedException) {
                        Log.i(TAG, "direct: renouvellement interrompu")
                    } catch (t: Throwable) {
                        Log.w(TAG, "direct: renouvellement impossible " +
                            "(${t::class.java.simpleName} : ${t.message})")
                    }
                }.apply { name = "oqee-licence"; start() }
                status("5/5 direct continu ${video.width}x${video.height} (licence ~13 min)")
            } else {
                feed.close()
                status("5/5 decodage ${video.width}x${video.height} (${samples.size} images)")
            }
            // Veille d'arret : l'ecran peut demander la fin du direct (changement de chaine).
            stopWatcher = Thread {
                try {
                    while (!stopRequested.get()) {
                        Thread.sleep(150)
                    }
                    Log.i(TAG, "lecteur: arret du flux demande")
                } catch (_: InterruptedException) {
                }
                liveRunning.set(false)
                audioRunning.set(false)
                feed.close()
                audioFeedRef?.close()
            }.apply { name = "oqee-arret-flux"; start() }

            val rendered = decode(track, feed, kid, drm, openedSession, surface, video.frameRate,
                options, clock, status, stopRequested, if (options.live) audioEnded else null)
            liveRunning.set(false)
            producer?.interrupt()
            renewer?.interrupt()
            audioRunning.set(false)
            audioProducer?.interrupt()
            val served = feed.served
            Log.i(TAG, "lecteur: images rendues a l'ecran = $rendered / $served")
            val audio = awaitAudio()
            val audioLine = if (audio == null) "" else " + audio ${audio.describe()}"
            lastFailure = Failure.NONE
            status("Termine : $rendered images rendues sur $served$audioLine")
        } catch (t: Throwable) {
            Log.e(TAG, "lecteur: echec ${t::class.java.simpleName} : ${t.message}", t)
            status("Echec : ${t::class.java.simpleName}")
        } finally {
            stopWatcher?.interrupt()
            // Filet : le bilan est journalise meme quand le direct s'est arrete sur un echec
            // (dans le chemin normal, `awaitAudio` a deja rejoint le fil et revient aussitot).
            val audio = awaitAudio()
            if (audio != null) {
                Log.i(TAG, "lecteur: audio ${audio.describe()}" +
                    (if (audio.error != null) " (${audio.error})" else ""))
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
            Log.i(TAG, "lecteur: ===== fin du flux =====")
        }
    }

    /** Echelle des echantillons video (celle du manifeste quand elle est declaree). */
    private fun anchorScaleOf(samples: List<Fmp4.Sample>): Long =
        samples.firstOrNull()?.timescale?.takeIf { it > 0 } ?: 90_000L

    /**
     * Morceau de contenu vraiment envoye au decodeur : a partir de l'image synchrone qui precede
     * l'ancre. Les echantillons plus vieux sont deja la (charges avec les 4 creneaux) mais n'ont
     * rien a decoder quand l'ancre est posee a la pointe du direct.
     */
    private fun samplesFromAnchor(samples: List<Fmp4.Sample>, anchor: Fmp4.Sample): List<Fmp4.Sample> {
        val position = samples.indexOfFirst { it === anchor }.coerceAtLeast(0)
        if (position == 0) {
            return samples
        }
        var start = position
        while (start > 0 && !samples[start].isSync) {
            start--
        }
        Log.i(TAG, "lecteur: decodage repris a l'image synchrone $start / ${samples.size} " +
            "(les $start echantillons plus vieux sont laisses de cote)")
        return samples.subList(start, samples.size)
    }

    /**
     * gateAudio : attendre que le son soit a l'heure du direct avant que la pompe video rende
     * la premiere image, puis recaler l'ancre sur ce point.
     *
     * Mesure du demarrage (IA/tools/amorce.py) : l'ancre est posee, les 4 segments video sont
     * deja en memoire, l'image demarre ~1 s plus tard ; l'amorce audio, elle, doit telecharger
     * 5 fragments un par un (~140 ms chacun) puis demarrer son decodeur, et se retrouve ~2,9 s
     * apres l'ancre — avec 3 541 ms de son jetees pour rattraper. L'ecran donne donc ~2 s d'images
     * sans voix. En attendant le son, les images de ce debut sont ecartees par la pompe video
     * (lateDrop) avant d'etre affichees : plus de son manquant, et les deux pompes partent
     * ensemble a l'heure du direct.
     */
    private fun gateOnAudio(clock: MediaClock, primed: AtomicBoolean, primedAt: AtomicLong,
                            firstUnit: Fmp4.Sample, options: Options) {
        val began = SystemClock.uptimeMillis()
        val deadline = began + GATE_AUDIO_MS
        while (!primed.get() && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(30)
        }
        val waited = SystemClock.uptimeMillis() - began
        val loaded = clock.mediaUsOf(firstUnit.units, firstUnit.timescale)
        val target = if (primed.get() && primedAt.get() > 0) primedAt.get() else clock.mediaUsNow()
        Log.i(TAG, "lecteur: premiere image attendue " + waited + " ms (son a " +
            (target - loaded) / 1_000 + " ms du contenu video deja charge" +
            (if (primed.get()) ")" else ", image quand meme)"))
        if (options.clockRebase && target > 0) {
            clock.rebase(target)
        }
    }

    private fun securityLevel(drm: MediaDrm): String =
        try {
            drm.getPropertyString("securityLevel")
        } catch (_: Throwable) {
            "?"
        }

    private fun decode(
        track: Fmp4.Track,
        feed: BatchFeed<Fmp4.Sample>,
        kidHex: String,
        drm: MediaDrm,
        session: ByteArray,
        surface: Surface,
        frameRate: Int,
        options: Options,
        clock: MediaClock,
        status: (String) -> Unit,
        stop: AtomicBoolean,
        /** Direct seulement : la pompe audio a termine, il faut rendre la main et repartir. */
        audioEnded: AtomicBoolean? = null,
    ): Int {
        val codecName = options.codecName
        var codec: MediaCodec? = null
        var rendered = 0
        var decoded = 0
        var cryptoErrors = 0
        var skipped = 0
        try {
            codec = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat("video/avc", track.width, track.height)
            val csdLabel = applyCsd(format, track, options.csdMode)
            if (frameRate > 0) {
                format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            }
            val crypto = MediaCrypto(WIDEVINE, session)
            codec.configure(format, surface, crypto, 0)
            codec.start()
            Log.i(TAG, "lecteur: $codecName configure ($csdLabel) session DRM " +
                securityLevel(drm))
            Log.i(TAG, "lecteur: format d'entree ${codec.inputFormat}")
            Log.i(TAG, "lecteur: format de sortie juste apres start ${codec.outputFormat}")

            val info = MediaCodec.BufferInfo()
            val cryptoInfo = MediaCodec.CryptoInfo()
            val kid = NativeLicense.hexToBytes(kidHex)

            // Les echantillons parviennent par lots (un fragment media = un lot). En mode figure
            // la file est fermee juste apres le premier lot, ce qui reproduit l'appel precedent ;
            // en mode direct le producteur en amene sans cesse.
            var current: List<Fmp4.Sample>? = null
            var next = 0
            var inputStarved = 0
            var outputIdle = 0
            var negativeSeen = 0
            var timedOut = false
            var late = 0
            var droppedLate = 0
            var lateStreak = 0
            var lastDriftMs = 0L
            var lastLatenessMs = 0L
            // Duree d'un creneau (ms) et profondeur de la file, publiees sur l'horloge : le
            // glissement accepte ne doit pas emprunter plus que ce que l'image a vraiment en banque.
            var lastBatchUnits = -1L
            var liveSlotMs = 3_200L

            /** Prochain lot non epuise ; nul quand le producteur ne fournit plus rien. */
            fun currentBatch(timeoutMs: Long): List<Fmp4.Sample>? {
                val running = current
                if (running != null && next < running.size) {
                    return running
                }
                while (true) {
                    val fresh = feed.poll(timeoutMs) ?: return null
                    if (fresh.isNotEmpty()) {
                        val opening = fresh.first().units
                        if (lastBatchUnits in 0 until opening) {
                            liveSlotMs = (opening - lastBatchUnits) * 1_000 /
                                maxOf(fresh.first().timescale, 1L)
                        }
                        lastBatchUnits = opening
                        current = fresh
                        next = 0
                        return fresh
                    }
                }
            }

            val firstBatch = currentBatch(3_000)
            if (firstBatch == null) {
                Log.w(TAG, "lecteur: aucun fragment recu du producteur")
                return 0
            }

            // Le direct doit demarrer sur une image synchrone : commencer au milieu d'une chaine
            // de previsions laisse le decodeur sans image de reference.
            if (options.startAtSync) {
                val first = firstBatch.indexOfFirst { it.isSync && startsWithIdr(it) }
                    .takeIf { it >= 0 }
                    ?: firstBatch.indexOfFirst { startsWithIdr(it) }
                if (first > 0) {
                    skipped = first
                    Log.i(TAG, "lecteur: saut de $first echantillons avant la premiere image cle")
                }
                next = first.coerceAtLeast(0)
            }

            // Base de temps : tfdt des flux Free ~= 1,6e14 (horodatage d'epoch, en 90 000 e/s).
            // Le multiplier tel quel par 1 000 000 deborde un Long : le decodeur recevait des
            // horodatages absurdement negatifs (log tv-tf1-native : rendues=0).
            val firstSample = firstBatch.getOrElse(next) { firstBatch.first() }
            val unitsBase = firstSample.units
            // Le rendu part de l'horloge commune, pas de l'instant ou la pompe demarre : sinon
            // l'audio, parti plus tot, court devant l'image.
            val wallBase = clock.wallFor(clock.mediaUsOf(firstSample.units, firstSample.timescale))
            val deadline = if (options.maxRunMs > 0)
                android.os.SystemClock.uptimeMillis() + options.maxRunMs
            else Long.MAX_VALUE
            Log.i(TAG, "lecteur: amorce video " +
                (android.os.SystemClock.uptimeMillis() - wallBase) + " ms apres l'heure du flux")

            // Certaines variantes materielles attendent les parametres H.264 dans un tampon
            // BUFFER_FLAG_CODEC_CONFIG avant les echantillons chiffres.
            if (options.codecConfig) {
                val config = annexBRecords(track)
                val index = if (config != null) dequeueInput(codec) else -1
                if (config != null && index >= 0) {
                    val buffer = codec.getInputBuffer(index)
                    if (buffer != null) {
                        buffer.clear()
                        buffer.put(config)
                        cryptoInfo.numSubSamples = 0
                        cryptoInfo.numBytesOfClearData = intArrayOf(config.size)
                        cryptoInfo.numBytesOfEncryptedData = intArrayOf(0)
                        cryptoInfo.key = kid
                        cryptoInfo.iv = ByteArray(16)
                        // 0 = MODE_UNENCRYPTED : les parametres ne sont pas chiffrees.
                        cryptoInfo.mode = 0
                        codec.queueSecureInputBuffer(index, 0, cryptoInfo, 0,
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                        Log.i(TAG, "lecteur: tampon CODEC_CONFIG envoye (${config.size} o, SPS+PPS Annex-B)")
                    }
                } else {
                    Log.w(TAG, "lecteur: CODEC_CONFIG ignore (SPS/PPS ou tampon d'entree indisponibles)")
                }
            }

            // Les tampons d'entree libres sont remplis avant d'attendre l'heure d'affichage.
            // Avant ce correctif la pompe envoyait un echantillon puis en recevait un, par
            // tour : le decodeur restait inactif pendant les attentes imposees par le direct
            // (40 ms par image a 25 i/s), traiterait d'une image, et finissait par jeter les
            // images « en retard » — le sautillement constate a l'oeil.
            var scratch: ByteArray? = null
            var inputBroken = false

            /** 1 : un echantillon de plus ; 0 : aucun tampon d'entree libre ; -1 : plus
            d'echantillon sous la main (le producteur est en retard). */
            fun queueOneSample(): Int {
                val batch = currentBatch(0) ?: return -1
                if (next >= batch.size) {
                    return -1
                }
                val inputIndex = codec.dequeueInputBuffer(0)
                if (inputIndex < 0) {
                    return 0
                }
                val sample = batch[next]
                val input = codec.getInputBuffer(inputIndex)
                if (input == null) {
                    Log.w(TAG, "lecteur: tampon d'entree nul a l'echantillon $next")
                    inputBroken = true
                    return -1
                }
                input.clear()
                // Le separateur de 4 octets est remplace par 4 octets de start code : taille
                // inchangee, donc le motif clair/chiffre declare par senc reste juste tant que
                // la zone claire couvre ce separateur. Sinon on laisse l'echantillon en AVCC
                // (le decrypteur perdrait le decalage).
                var payload = sample.data
                var payloadSize = sample.data.size
                val converted = options.annexBSamples && sample.clearBytes >= 4
                if (converted) {
                    // Le tampon de reecriture est reemploye : ~100 ko par echantillon, 25 par
                    // seconde — la BRAVIA n'a pas la memoire pour ce menage-la, et une pause
                    // du ramasse-miettes saute une image.
                    var buffer = scratch
                    if (buffer == null || buffer.size < sample.data.size) {
                        buffer = ByteArray(maxOf(sample.data.size, 96 * 1024))
                        scratch = buffer
                    }
                    val written = annexBInto(buffer, sample.data)
                    if (written >= 0) {
                        payload = buffer
                        payloadSize = written
                    }
                }
                if (decoded == 0) {
                    Log.i(TAG, "lecteur: 1er echantillon : taille $payloadSize clair " +
                        sample.clearBytes + " chiffre " + sample.encryptedBytes +
                        " format=" + if (payload === sample.data) "AVCC" else "Annex-B")
                }
                if (options.annexBSamples && !converted && sample.clearBytes < 4) {
                    Log.w(TAG, "lecteur: zone claire (${sample.clearBytes} o) plus courte que le " +
                        "separateur de NAL : echantillons laisses en AVCC a l'echantillon $next")
                }
                input.put(payload, 0, payloadSize)

                val clear = sample.clearBytes.coerceIn(0, payloadSize)
                val encrypted = sample.encryptedBytes.coerceIn(0, payloadSize - clear)
                if (clear + encrypted != payloadSize) {
                    Log.w(TAG, "lecteur: motif de chiffrement incoherent a l'echantillon $next " +
                        "(clair $clear + chiffre $encrypted != $payloadSize)")
                }
                cryptoInfo.numSubSamples = 1
                cryptoInfo.numBytesOfClearData = intArrayOf(clear)
                cryptoInfo.numBytesOfEncryptedData = intArrayOf(encrypted)
                cryptoInfo.key = kid
                cryptoInfo.iv = sample.iv
                // 1 = MODE_CENC (la constante publique MediaCodec.CryptoInfo.MODE_CENC n'existe
                // qu'a partir d'API 31 ; MODE_UNENCRYPTED vaut 0, ce qui produisait
                // « Encrypted subsamples found in allegedly unencrypted data », log tv-native-1057).
                cryptoInfo.mode = 1

                codec.queueSecureInputBuffer(
                    inputIndex, 0, cryptoInfo,
                    presentationTimeUs(sample, unitsBase, options), 0)
                decoded++
                next++
                return 1
            }

            // Pompe entree/sortie : sans elle, dequeueOutputBuffer renvoie d'abord
            // INFO_OUTPUT_FORMAT_CHANGED (-2) et le code précédent s'arretait la,
            // ce qui donnait « decodees=240 rendues=0 » (log tv-native-1059).
            while (true) {
                if (stop.get()) {
                    Log.i(TAG, "lecteur: pompe interrompue sur demande")
                    break
                }
                var queued = 0
                var outOfSamples = false
                while (true) {
                    val result = queueOneSample()
                    if (result == 1) {
                        queued++
                        if (queued >= options.inputLead) {
                            break
                        }
                        continue
                    }
                    outOfSamples = result == -1
                    break
                }
                if (inputBroken) {
                    break
                }
                if (queued > 0) {
                    inputStarved = 0
                } else if (outOfSamples) {
                    inputStarved++
                    // Rien sous la dent : laisser au producteur le temps d'amener un lot.
                    currentBatch(200)
                }
                val out = codec.dequeueOutputBuffer(info, 20_000)
                when {
                    out >= 0 -> {
                        if (rendered < 3) {
                            Log.i(TAG, "lecteur: image $rendered pts=${info.presentationTimeUs} " +
                                "taille=${info.size} drapeaux=0x" + "%08x".format(info.flags))
                        }
                        // Calage sur l'horloge commune : les images partent a l'heure du direct
                        // (sans cela elles partent a la vitesse du decodeur, ~26 i/s, et l'ecran
                        // « avance »). Une image trop vieille n'est pas affichee : trainer
                        // derriere le son est bien plus visible qu'une image perdue.
                        var latenessMs = lastLatenessMs
                        val targetMs = wallBase + info.presentationTimeUs / 1_000
                        val now = android.os.SystemClock.uptimeMillis()
                        // Mesure brute : ecart a l'heure du flux, glissement accepte compris.
                        val drift = now - targetMs
                        lastDriftMs = drift
                        // Le glissement demande par l'asservissement se pose par paliers : le pas
                        // est fait ici, image par image, puisque c'est ici qu'est decidee l'heure
                        // d'affichage. Positif = image retardee, negatif = image avancee.
                        clock.stepSlip(now)
                        // Heure d'affichage reelle. Une image rendue en retard par rapport a
                        // CETTE heure-la reste une image perdue.
                        val dueMs = targetMs + clock.presentationSlipMs
                        when {
                            dueMs - now >= 2 -> {
                                // Attend vraiment l'heure du direct. L'attente etait plafonnee a
                                // 500 ms : apres un trou du direct l'image etait rendue jusqu'a
                                // 2 771 ms trop tot (TF1, 6 nov. 17:07) et le son restait derriere
                                // l'image pendant de longues secondes. On plafonne l'attente, on ne
                                // rend jamais une image en avance.
                                var remaining = dueMs - now
                                var stalled = 0L
                                while (remaining >= 2 && stalled < MAX_IMAGE_STALL_MS && !stop.get()) {
                                    if (stalled == 0L && remaining > STALL_LOG_MS) {
                                        Log.w(TAG, "lecteur: image attendue dans $remaining ms " +
                                            "(le direct a laisse du contenu de cote)")
                                    }
                                    val pause = minOf(remaining, 100L)
                                    Thread.sleep(pause)
                                    stalled += pause
                                    remaining = dueMs - android.os.SystemClock.uptimeMillis()
                                }
                                codec.releaseOutputBuffer(out, true)
                                latenessMs = android.os.SystemClock.uptimeMillis() - targetMs
                                rendered++
                                lateStreak = 0
                            }
                            now - dueMs > options.lateDropMs -> {
                                late++
                                droppedLate++
                                lateStreak++
                                if (late <= 3 || late % 100 == 0) {
                                    Log.w(TAG, "lecteur: image en retard de $drift ms, ignoree " +
                                        "($late au total)")
                                }
                                codec.releaseOutputBuffer(out, false)
                            }
                            else -> {
                                codec.releaseOutputBuffer(out, true)
                                latenessMs = android.os.SystemClock.uptimeMillis() - targetMs
                                rendered++
                                lateStreak = 0
                            }
                        }
                        outputIdle = 0
                        lastLatenessMs = latenessMs
                        // La mesure video est le retard REEL de l'image affichee, glissement
                        // applique compris : c'est ce que l'oeil voit, donc ce que la loi doit
                        // connaitre. L'ancienne mesure (ecart a l'heure du flux moins le
                        // glissement) soldait le glissement deux fois et la boucle ne voyait
                        // jamais l'effet de sa propre manoeuvre.
                        clock.noteVideoPhase(latenessMs, droppedLate.toLong())
                        if (rendered > 0 && rendered % 125 == 0) {
                            Log.i(TAG, "lecteur: phase direct image $latenessMs ms " +
                                (if (latenessMs > 0) "en retard" else "en avance") +
                                " (rendues $rendered, ignorees $droppedLate, glissement " +
                                "${clock.presentationSlipMs} ms, decodeur $drift ms)")
                        }
                        if (options.catchUp && lateStreak > 40) {
                            Log.w(TAG, "lecteur: $lateStreak images de suite en retard (dernier " +
                                "$lastDriftMs ms) : saut a l'heure du direct")
                            feed.dropStale(1)
                            current = null
                            next = 0
                            lateStreak = 0
                        }
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.i(TAG, "lecteur: format de sortie ${codec.outputFormat}")
                    }
                    else -> {
                        if (negativeSeen < 3) {
                            Log.i(TAG, "lecteur: dequeueOutputBuffer -> $out " +
                                "(TRY_AGAIN_LATER=-1, FORMAT_CHANGED=-2)")
                        }
                        negativeSeen++
                        outputIdle++
                    }
                }

                if (rendered % 25 == 24) {
                    clock.noteVideoFeed(feed.pending, liveSlotMs)
                    // Mesure de banc : journal (et bandeau du lecteur), plus l'ecran. Un status
                    // periodique rearme l'effacement de la barre : elle ne disparait jamais.
                    Log.i(TAG, "lecteur: decodees=$decoded rendues=$rendered ecart=${lastDriftMs} ms " +
                        "ignorees=$droppedLate fragments en file ${feed.pending}")
                }
                if (outOfSamples && outputIdle > 25) {
                    break
                }
                if (inputStarved > 10 || outputIdle > 120) {
                    break
                }
                if (audioEnded != null && audioEnded.get()) {
                    Log.w(TAG, "lecteur: la piste audio a termine en plein direct, relance du cycle")
                    break
                }
                if (android.os.SystemClock.uptimeMillis() > deadline) {
                    timedOut = true
                    break
                }
            }
            Log.i(TAG, "lecteur: pompe terminee (saut $skipped, entrees ${feed.served}, entree affamee " +
                "$inputStarved, sorties oisives $outputIdle, codes negatifs $negativeSeen, " +
                "images ignorees $droppedLate, dernier ecart $lastDriftMs ms, timeout=$timedOut)")
        } catch (e: MediaCodec.CryptoException) {
            cryptoErrors++
            Log.e(TAG, "lecteur: CryptoException : ${e.message} (${cryptoCodes(e)})")
            status("Erreur DRM au decodage : ${e.message}")
        } catch (e: MediaCodec.CodecException) {
            Log.e(TAG, "lecteur: CodecException isRecoverable=${e.isRecoverable} : ${e.message}")
            status("Erreur du decodeur : ${e.message}")
        } catch (t: Throwable) {
            Log.e(TAG, "lecteur: echec decodage ${t::class.java.simpleName} : ${t.message}")
            status("Echec decodage : ${t::class.java.simpleName}")
        } finally {
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            Log.i(TAG, "lecteur: decodees=$decoded rendues=$rendered erreursCrypto=$cryptoErrors")
        }
        return rendered
    }

    /**
     * Retard maximal que le producteur comble apres un rechargement de manifeste, en creneaux de
     * 3,2 s. Les creneaux plus vieux sont deja trop ageux pour etre joues (la pompe les jette) et
     * le temps passe a les telecharger creuse le retard : 5 creneaux combles en rafale laissent
     * le son 3,2 s derriere l'image (mesure TF1 du 6 nov., 15:40).
     *
     * 3 = la marge de production (lookahead 3, reglage fige). Les 17 recharges a 3 creneaux de
     * retard de la mesure de 2 h n'ont jete aucun son et laisse la phase a 35-50 ms : ce niveau
     * est normal. Seules les 2 recharges a 4 et 5 creneaux ont décroche. Le seuil 2, teste a
     * 16:51, sautait un creneau sur les memes recharges a 3 : l'image bondissait de 3,2 s.
     */
    private const val MAX_LIVE_BACKFILL_SLOTS = 5

    /**
     * Marge (ms) a garder entre le telechargement d'un creneau et le moment ou son premier
     * echantillon doit paraitre a l'ecran : `lookAheadSegments` creneaux, soit la place que
     * prennent la file, le decodeur et la sortie audio. Le manifeste annonce la meme valeur
     * (`suggestedPresentationDelay` PT9.6S sur TF1).
     *
     * Attention au sens : `wallFor(creneau)` est l'heure d'AFFICHAGE, le creneau doit donc etre
     * telecharge avant. Pose en plus (05/12, versionCode 110), le producteur s'endormait de
     * 9,6 s de trop : la file se vidait, la pompe video declarait « fin du flux » et tout
     * redemarrait toutes les 25 s.
     */
    private const val LIVE_FETCH_LEAD_MS = 9_600L

    /**
     * Retard (ms) sur l'horloge du flux au-dela duquel le producteur reprend sans telecharger :
     * deux creneaux. Au-dela, les creneaux restants ne seraient plus joues par les pompes (le son
     * est jete comme trop vieux, l'image comme trop tardive) et le temps passe a les telecharger
     * creuserait le retard.
     */
    private const val LIVE_SLOT_LATE_MAX_MS = 6_400L

    /** Sommeil maximal d'une iteration : une ancre fautive ne doit pas figer le producteur. */
    private const val LIVE_SLEEP_MAX_MS = 8_000L

    /**
     * Producteur de fragments du direct continu : telecharge au rythme de l'emission et alimente
     * la file du consommateur, de la video comme de l'audio (les deux pistes ont le meme pas,
     * 288 000 / 90 000 = 3,2 s, mesure TF1). Le rythme est calibre sur la duree du fragment :
     * telecharger plus vite que l'emission eloignerait l'ecran du direct (la pompe, elle, est
     * calee sur l'horloge du flux).
     *
     * Les timelines OQEE couvrent plusieurs heures (4 502 creneaux vus sur TF1) mais `Mpd` ne
     * garde que les plus recents : le manifeste est relu quand la fenetre annoncee est epuisee,
     * puis la reprise se fait au premier creneau inconnu.
     */
    private fun produceLive(
        representation: Mpd.Representation,
        manifestUrl: String,
        times: List<Long>,
        lastTime: Long,
        kidHex: String?,
        feed: BatchFeed<Fmp4.Sample>,
        keepGoing: AtomicBoolean,
        options: Options,
        clock: MediaClock,
        label: String = "video",
    ) {
        var declared = times
        var current = representation
        var lastFetched = lastTime
        val timescale = if (representation.timescale > 0) representation.timescale else 90_000L
        var step = if (declared.size >= 2) declared[1] - declared[0] else 288_000L
        if (step <= 0) {
            step = 288_000L
        }
        val slotMs = step * 1_000L / timescale
        var position = (declared.indexOfLast { it == lastFetched } + 1)
            .takeIf { it > 0 }
            ?: (declared.size - options.segments).coerceAtLeast(0)
        val lookTarget = options.lookAheadSegments.coerceAtLeast(1)
        var misses = 0
        var delivered = 0
        var dry = 0
        var waits = 0
        var holes = 0
        Log.i(TAG, "direct: producteur $label lance (creneau $position sur ${declared.size}, " +
            "pas $step / $timescale)")
        try {
            while (keepGoing.get()) {
                if (position >= declared.size) {
                    val refreshed = NativeHttp.get(manifestUrl, SessionBridge.requestHeaders())
                    if (refreshed == null || refreshed.status !in 200..299) {
                        Log.w(TAG, "direct: rechargement du manifeste refuse " +
                            "(${refreshed?.status ?: "aucune reponse"})")
                        break
                    }
                    val xml = String(refreshed.body, Charsets.UTF_8)
                    val fresh = if (label == "audio") Mpd.audioRepresentations(xml)
                        else Mpd.videoRepresentations(xml)
                    val replacement = fresh.firstOrNull { it.id == current.id }
                    if (replacement == null) {
                        Log.w(TAG, "direct: representation ${current.id} absente du manifeste recharge")
                        break
                    }
                    declared = replacement.segmentTimes
                    current = replacement
                    val resume = declared.indexOfFirst { it > lastFetched }
                    if (declared.isEmpty() || resume < 0) {
                        // Rien de plus recent que le dernier creneau telecharge : le direct n'a
                        // pas avance. Reprendre au creneau annonce le plus ancien faisait bondir
                        // la piste de plus de trois minutes en arriere (rafales d'images jetees,
                        // et le son trainait derriere l'image).
                        waits++
                        Log.i(TAG, "direct: manifeste recharge (${declared.size} creneaux, rien " +
                            "de nouveau apres $lastFetched) : attente du prochain creneau")
                        if (waits > MAX_LIVE_WAITS) {
                            Log.w(TAG, "direct: le $label ne bouge plus apres $waits rechargements")
                            break
                        }
                        Thread.sleep(LIVE_WAIT_MS)
                        continue
                    }
                    waits = 0
                    position = resume
                    // Ne jamais combler un retard plus large que la marge de production. Mesure
                    // du 6 nov. sur TF1 (logs/tv-soir-tf1-1444.log, 15:40) : le producteur a
                    // repris 5 creneaux en arriere, les a telecharger en rafale, la pompe audio
                    // a jete 5 333 ms de son trop vieux puis a manque de matiere ; le son est
                    // reste 3,2 s derriere l'image et l'auto-rattrapage (plafonne a 3 s de son
                    // supprime) n'a jamais rattrape. Un creneau perime ne rattrape jamais le
                    // direct : il coute du temps de telechargement et creuse le retard.
                    val backlog = declared.size - 1 - position
                    val allowed = MAX_LIVE_BACKFILL_SLOTS
                    if (backlog > allowed) {
                        val skipped = backlog - allowed
                        position += skipped
                        holes++
                        val holeMs = skipped * step * 1_000L / timescale
                        // Une piste qui saute du contenu ne paie que ce qu'elle a vraiment gagne.
                        // Le creneau ecarte est le plus vieux : quand il est deja perime, le
                        // contenu repris est a l'heure du direct et les pompes n'ont rien a
                        // rattraper (l'image attend son heure, le son jette ce qui est trop vieux).
                        // Mesure TF1 du 6 nov. 21:15 : 3 200 ms de silence inseres pour un trou
                        // deja perime -> son 3 s derriere l'image, jamais rattrape (plafond de
                        // 3 000 ms de son supprime atteint, corrections ensuite refusees).
                        val aheadMs = -clock.lateness(clock.mediaUsOf(declared[position], timescale))
                        val compensated = if (label == "audio" && clock.sharedAudio)
                            minOf(holeMs, aheadMs.coerceAtLeast(0L), MAX_AUDIO_HOLE_COMPENSATE_MS)
                        else
                            0L
                        if (compensated > 0) {
                            clock.requestAudioShift(compensated)
                        }
                        // Le creneau ecarte n'arrivera jamais jusqu'a la pompe : a compter avec
                        // le contenu qu'elle joue, sinon sa mesure de contenu serait en retard de
                        // ce qu'elle n'a jamais eu a jouer.
                        clock.noteProducerGap(label, holeMs, "trou $holes du direct")
                        Log.w(TAG, "direct: $label en retard de $backlog creneaux : les $skipped " +
                            "plus vieux sont laisses de cote (trou $holes du direct, $holeMs ms, " +
                            (if (aheadMs >= 0) "reprise $aheadMs ms avant l'heure du direct"
                                else "reprise deja $aheadMs ms par rapport a l'heure du direct") +
                            ", " +
                            (if (label == "audio")
                                (if (compensated > 0) "$compensated ms combles en silence"
                                    else "rien a combler : le son est deja a l'heure")
                                else "combles a l'ecran") +
                            ", reprise en $position sur ${declared.size})")
                    }
                    Log.i(TAG, "direct: manifeste recharge (${declared.size} creneaux, reprise " +
                        "en $position apres $lastFetched)")
                }

                // Reprise sur l'horloge du flux, sans attendre la fin de la fenetre annoncee :
                // le producteur libre (rythme « creneau - telechargement ») partait a la derive de
                // +/-10 ms par seconde et ne se reprenait qu'au rechargement du manifeste, en
                // sautant un creneau (mesure TF1 du 5 dec. : un trou de 3,2 s toutes les 4 a 8 min,
                // le son a la derive jusqu'au zapping). Telecharger un creneau que les pompes
                // jetteraient comme trop vieux ne sert a rien : on reprend apres.
                if (clock.anchored) {
                    val due = clock.wallFor(clock.mediaUsOf(declared[position], timescale)) -
                        LIVE_FETCH_LEAD_MS
                    val late = android.os.SystemClock.uptimeMillis() - due
                    val room = declared.size - 1 - position
                    if (late > LIVE_SLOT_LATE_MAX_MS && room > 0) {
                        val skip = ((late + slotMs - 1) / slotMs).toInt().coerceAtMost(room)
                        if (skip > 0) {
                            holes++
                            clock.noteProducerGap(label, skip * slotMs, "reprise a l'heure du direct")
                            position += skip
                            Log.w(TAG, "direct: $label $late ms en retard sur l'horloge du flux : " +
                                "$skip creneau(x) non telecharge(s) (trou $holes, reprise en " +
                                "$position sur ${declared.size})")
                        }
                    }
                }

                val time = declared[position]
                val started = android.os.SystemClock.uptimeMillis()
                val segment = NativeHttp.get(current.segmentUrl(time))
                val took = android.os.SystemClock.uptimeMillis() - started
                if (took > 1_200 && segment != null && segment.status in 200..299) {
                    Log.w(TAG, "direct: fragment $time recupere en $took ms " +
                        "(${segment.body.size / 1024} ko, ${segment.body.size * 1000L / (took + 1) / 1024} ko/s) " +
                        "- le telechargement prend plus de la moitie du creneau")
                }
                if (segment == null || segment.status !in 200..299) {
                    misses++
                    if (misses == 3 || misses % 25 == 0) {
                        Log.w(TAG, "direct: fragment $time indisponible " +
                            "(${segment?.status ?: "aucune reponse"}) apres $misses tentatives")
                    }
                    Thread.sleep(400)
                    continue
                }
                misses = 0
                position++
                lastFetched = time
                val batch = Fmp4.readSamples(listOf(segment.body), kidHex, current.frameRate,
                    timescale, current.segmentDuration)
                if (batch.isEmpty()) {
                    Log.w(TAG, "direct: fragment $time sans echantillon exploitable")
                } else if (!feed.offer(batch)) {
                    // Le fragment le plus frais est parti : la pompe ne le jouera pas, et sa
                    // tete de lecture, elle, aura quand meme avance de la duree du creneau.
                    val lost = step * 1_000L / timescale
                    clock.noteProducerGap(label, lost, "fragment $time abandonne")
                    Log.w(TAG, "direct: file du decodeur pleine : fragment $time abandonne " +
                        "($lost ms pour la $label)")
                } else {
                    delivered += batch.size
                }

                // Ou doit-on etre reveille pour le prochain creneau ? Sur l'heure du flux, pas sur
                // la duree de la derniere iteration : ainsi aucune seconde perdue (retry HTTP,
                // relecture du manifeste, ecriture du journal, decodeur presse) ne se cumule, et
                // l'ecart audio/image ne peut plus partir a la derive. Sans ancre (amorce), le
                // rythme provisoire reste celui de la duree du creneau.
                val lead = feed.pending
                val nextTime = if (position < declared.size) declared[position] else lastFetched + step
                // Le producteur cale d'abord sur la matiere qu'il a deja en main, ensuite sur
                // l'heure du mur. Lecons du lecteur web (Shaka : bufferingGoal 10 s, stallEnabled)
                // et mesure TF1 du 5 dec. (pid 15706) : cale sur « heure du creneau - 9,6 s »,
                // l'audio ne pouvait jamais prendre d'avance, le creneau le plus recent du
                // manifeste tombant 6 a 7 s apres l'heure de l'horloge. Le telechargement partait
                // donc a l'instant ou la pompe en avait besoin : file a zero (« file du audio vide
                // (2 fois) »), pompe seche, essai casse, 8 s de son perdu. Des qu'il manque de la
                // matiere on telecharge sans trainer ; quand la pompe a ses creneaux d'avance on
                // tient un creneau par creneau, sans derive (le produit ne peut jamais depasser
                // les creneaux annonces par le manifeste).
                val waitMs = when {
                    lead >= lookTarget -> slotMs - (android.os.SystemClock.uptimeMillis() - started)
                    position < declared.size -> 0L
                    clock.anchored -> clock.wallFor(clock.mediaUsOf(nextTime, timescale)) -
                        LIVE_FETCH_LEAD_MS - android.os.SystemClock.uptimeMillis()
                    else -> slotMs - (android.os.SystemClock.uptimeMillis() - started)
                }
                // La reserve est videe : on ne dort plus jusqu'a l'echeance du creneau, on veille
                // sa publication de pres. Mesure du 05/12 (TF1, pid 20850, 18:02:44 -> 18:03:34,
                // logs/tv-ecoute-tf1-148-1757.log) : « file du audio vide », la file reste a zero
                // pendant 50 s parce que le producteur attend l'echeance calculee au lieu de
                // prendre le creneau des qu'il parait. La piste audio de 1 s se vide, la tete de
                // lecture cale sur l'heure du direct pendant que rien n'est joue : le son part a la
                // derive de 70 ms par seconde (-191 ms puis -3 353 ms) sans que la phase le voie,
                // l'image bute sur son plafond de glissement (2 500 ms) et le filet vide la piste :
                // 30 s de son a l'envers, d'ou le zapping demande par l'utilisateur.
                val sleepMs = if (lead < lookTarget) minOf(waitMs, LIVE_WAIT_MS) else waitMs
                if (sleepMs > 0) {
                    Thread.sleep(minOf(sleepMs, LIVE_SLEEP_MAX_MS))
                }
                if (lead == 0) {
                    dry++
                    // Le premier sechement compte aussi : un banc doit pouvoir les compter tous.
                    if (dry == 1 || dry % 25 == 0) {
                        Log.w(TAG, "direct: file du $label vide ($dry fois, $delivered echantillons " +
                            "servis) : le debit ne suit plus le rythme de l'emission")
                    }
                }
            }
        } catch (e: InterruptedException) {
            Log.i(TAG, "direct: producteur interrompu")
        } catch (t: Throwable) {
            Log.w(TAG, "direct: producteur arrete (${t::class.java.simpleName} : ${t.message})")
        } finally {
            feed.close()
            Log.i(TAG, "direct: producteur $label termine ($delivered echantillons servis, " +
                "${feed.pending} en file, $holes trou(s) du direct)")
        }
    }

    /**
     * Presente les parametres H.264 au decodeur selon l'hypothese testee. Le segment d'init de
     * Free declare un avcC de 56 octets dont les 4 derniers sont une extension (chromaInfo +
     * numSPSExt) : Kodi, lui, transmet un enregistrement avcC « propre » construit a partir des
     * SPS/PPS (git/xbmc/cores/VideoPlayer/DVDCodecs/Video/DVDVideoCodecAndroidMediaCodec.cpp:1438).
     */
    fun applyCsd(format: MediaFormat, track: Fmp4.Track, mode: String): String {
        val sps = track.sps
        val pps = track.pps
        val clean = rebuildAvcC(sps, pps)
        return when (mode) {
            "avcc" -> {
                val raw = track.csd
                if (raw != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(raw))
                    "avcC brut ${raw.size} o"
                } else {
                    applyCsd(format, track, "avcclean")
                }
            }
            "startcodes" -> {
                // Ce que MediaExtractor fournit au decodeur MTK, et ce qui fait sortir des images :
                // csd-0 = start code 00 00 00 01 + SPS, csd-1 = start code + PPS.
                val parameters = annexBRecords(sps, pps)
                if (parameters != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(parameters.copyOfRange(0, sps!!.size + 4)))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(parameters.copyOfRange(sps.size + 4, parameters.size)))
                    "csd-0=debut+SPS ${sps.size + 4} o, csd-1=debut+PPS ${pps!!.size + 4} o (modele MediaExtractor)"
                } else {
                    applyCsd(format, track, "avcc")
                }
            }
            "sps" -> {
                if (sps != null && pps != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    "csd-0=SPS ${sps.size} o, csd-1=PPS ${pps.size} o"
                } else {
                    applyCsd(format, track, "avcc")
                }
            }
            "annexb" -> {
                val records = annexBRecords(track)
                if (records != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(records))
                    "SPS+PPS en Annex-B ${records.size} o"
                } else {
                    applyCsd(format, track, "avcc")
                }
            }
            "none" -> "aucun csd (parametres lus dans les echantillons)"
            else -> {
                if (clean != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(clean))
                    "avcC reconstruit ${clean.size} o (sans extension)"
                } else {
                    applyCsd(format, track, "avcc")
                }
            }
        }
    }

    /** avcC sans la partie extension : en-tete + SPS + liste PPS. */
    private fun rebuildAvcC(sps: ByteArray?, pps: ByteArray?): ByteArray? {
        if (sps == null || pps == null || sps.size < 4) {
            return null
        }
        val out = ArrayList<Byte>(6 + 2 + sps.size + 1 + 2 + pps.size)
        out.add(1.toByte())                       // configurationVersion
        out.add(sps[1])                 // AVCProfileIndication
        out.add(sps[2])                 // profile_compatibility
        out.add(sps[3])                 // AVCLevelIndication
        out.add(0xFF.toByte())          // 6 bits reserves + lengthSizeMinusOne = 3
        out.add(0xE1.toByte())          // 3 bits reserves + numSPS = 1
        out.add(((sps.size shr 8) and 0xFF).toByte())
        out.add((sps.size and 0xFF).toByte())
        out.addAll(sps.toList())          // le SPS lui-meme
        out.add(1.toByte())              // numPPS = 1
        out.add(((pps.size shr 8) and 0xFF).toByte())
        out.add((pps.size and 0xFF).toByte())
        out.addAll(pps.toList())
        return out.toByteArray()
    }

    /** Echantillon AVCC (tailles sur 4 octets) -> start codes, taille totale inchangee. */
    fun annexBOf(data: ByteArray): ByteArray? {
        val out = ByteArray(data.size)
        return if (annexBInto(out, data) >= 0) out else null
    }

    /**
     * Meme presentation que annexBOf, mais ecrite dans un tampon fourni : la pompe video
     * recycle le sien au lieu d'en creer un de 100 ko pour chaque echantillon.
     * Renvoie le nombre d'octets ecrits, -1 si `data` n'est pas un enregistrement AVCC.
     */
    fun annexBInto(out: ByteArray, data: ByteArray): Int {
        var pos = 0
        var written = 0
        while (pos + 4 <= data.size) {
            val length = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            if (length <= 0 || pos + 4 + length > data.size) {
                return -1
            }
            if (written + 4 + length > out.size) {
                return -1
            }
            out[written] = 0
            out[written + 1] = 0
            out[written + 2] = 0
            out[written + 3] = 1
            data.copyInto(out, written + 4, pos + 4, pos + 4 + length)
            written += 4 + length
            pos += 4 + length
        }
        return if (written == data.size) written else -1
    }

    /** SPS puis PPS precedes d'un start code 00 00 00 01. */
    private fun annexBRecords(track: Fmp4.Track): ByteArray? = annexBRecords(track.sps, track.pps)

    /** SPS puis PPS precedes d'un start code 00 00 00 01. */
    private fun annexBRecords(sps: ByteArray?, pps: ByteArray?): ByteArray? {
        if (sps == null || pps == null) {
            return null
        }
        val start = byteArrayOf(0, 0, 0, 1)
        return start + sps + start + pps
    }

    /** L'echantillon commence-t-il par une image IDR (NAL 5) dans sa partie claire ? */
    private fun startsWithIdr(sample: Fmp4.Sample): Boolean {
        val data = sample.data
        val limit = minOf(sample.clearBytes, data.size)
        var pos = 0
        while (pos + 5 <= limit) {
            val length = ((data[pos].toInt() and 0xFF) shl 24) or ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            if (length <= 0) {
                break
            }
            if (data[pos + 4].toInt() and 0x1F == 5) {
                return true
            }
            pos += 4 + length
        }
        return false
    }

    /** Temps de presentation en microsecondes, relatif au premier echantillon decodé. */
    private fun presentationTimeUs(sample: Fmp4.Sample, unitsBase: Long, options: Options): Long {
        val scale = if (sample.timescale > 0) sample.timescale else 90_000L
        val units = if (options.absolutePts) sample.units else sample.units - unitsBase
        return units * 1_000_000L / scale
    }

    private fun dequeueInput(codec: MediaCodec): Int {
        for (attempt in 0 until 5) {
            val index = codec.dequeueInputBuffer(20_000)
            if (index >= 0) {
                return index
            }
        }
        return -1
    }

    fun cryptoCodes(e: MediaCodec.CryptoException): String {
        val parts = ArrayList<String>()
        for (name in listOf("getErrorCode", "getVendorError", "getOemError")) {
            try {
                parts += "$name=${MediaCodec.CryptoException::class.java.getMethod(name).invoke(e)}"
            } catch (_: Throwable) {
            }
        }
        return parts.joinToString(", ").ifEmpty { "indisponibles" }
    }
}
