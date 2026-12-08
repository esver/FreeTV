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

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Piste audio du direct : AAC (CENC) ou clair, decodee par MediaCodec avec la MEME session
 * Widevine que la video, puis rendue par AudioTrack.
 *
 * Choix volontaires :
 *  - les echantillons chiffres sont remis tels quels au decodeur, avec l'IV et l'identifiant de
 *    cle declares par `senc` : rien n'est dechiffre ici (c'est le role du CDM de l'appareil,
 *    comme dans Kodi + inputstream.adaptive) ;
 *  - l'AudioTrack est petit (environ 100 ms) : les ecritures bloquent, ce qui cale la pompe
 *    audio sur l'horloge de lecture et donc, a peu de chose pres, sur celle de la video ;
 *  - aucun jeton, aucune cle, aucun echantillon n'est journalise.
 */
object NativeAudio {

    private const val TAG = "FreeTvWebView"
    private const val MIME = "audio/mp4a-latm"
    private val WIDEVINE: UUID = NativeLicense.WIDEVINE

    /** Resultat d'un cycle audio, sans contenu sensible. */
    class Summary(val fed: Int, val outputs: Int, val sampleRate: Int, val channelCount: Int,
                  val error: String?) {
        fun describe(): String = "entres=$fed sorties=$outputs " +
            "echantillonnage=$sampleRate canaux=$channelCount" +
            (if (error != null) " erreur=$error" else "")
    }

    /**
     * Le format AAC n'est pas dans le fichier (le contenu est chiffre) : tout vient de l'en-tete
     * `esds`. Autant de candidats que de hypotheses, tries du plus fidele au plus reconstruit,
     * croises avec les decodeurs AAC presents sur cet appareil (le materiel MTK et le logiciel
     * Google ne tolèrent pas les memes csd-0).
     */
    private val DECODERS = listOf<String?>(null, "OMX.google.aac.decoder", "OMX.MTK.AUDIO.DECODER.DSPAAC")

    /** Libelle d'arret « trou du producteur » : distinct d'un echec de reglage, il se retente. */
    private const val NO_DATA = "producteur sans donnees"

    private const val PRIME_MS = 4_000L

    /** Delai d'attente de l'ancre video, puis attente maximale avant la premiere sortie audio. */
    private const val ANCHOR_WAIT_MS = 3_000L
    private const val PHASE_WAIT_MAX_MS = 8_000L

    /** Seuil des ecarts juges remarquables (amorce, decalage manuel a l'oreille). */
    private const val PHASE_LOG_MS = 40
    private const val PHASE_LOG_EVERY = 125

    /** Retard tolere par defaut avant d'ignorer un echantillon (reglable par adb : audiolate). */
    private const val AUDIO_LATE_MS = 120L

    /** Retard tolere seulement pendant l'amorce. L'amorce est la ou le decalage se cree : la
    tolerance large y laisse partir le son 120 ms derriere la premiere image, et l'auto-rattrapage
    doit recuperer ces 120 ms plus tard en sautant du dialogue. Une fois le premier echantillon
    joue, la tolerance large reprend (les trous du producteur ne doivent pas couper le son). */
    private const val PRIME_LATE_MS = 30L

    /**
     * Rattrapage automatique : bande morte, correction maximale, intervalle entre deux
     * corrections. Depuis la 1.4.5 la correction porte sur l'image, plus jamais sur le son :
     * un trou de 20 ms dans la piste audio s'entend, 4 ms de cadence sur l'image ne se voit pas.
     *
     * Bande morte mesuree sur la BRAVIA (application 45, 6 nov.) : a 60 ms le rattrapage
     * s'arretait des que labial passait sous 60 ms et laissait le son 45 a 55 ms derriere l'image
     * (`son -13 ms`, `image -35 ms` sur TF1) — le decalage que l'utilisateur voyait. A 30 ms la
     * boucle continue jusqu'a labial -4 a -18 ms (TF1 : -8 a -14, M6 : -4 a -18) et converge en
     * moins d'une minute, avec un depassement momentane (`son +68 ms`, corrige au tour suivant).
     * Sous 20 ms on nourrirait la boucle sans gain perceptible a l'oeil.
     */
    private const val AUTO_SYNC_DEAD_MS = 30L
    /** Correction maximum d'une fois (ms d'image decalee) : au-dela, la rampe perdrait un saut. */
    private const val IMAGE_NUDGE_MS = 300L
    private const val AUTO_SYNC_STEP_MS = 4_000L
    /** Pas raccourci quand l'ecart est deja visible : on ne le fait pas attendre 4 s de plus. */
    private const val IMAGE_STEP_MS = 1_000L
    /** Au-dela de cet ecart (ms) le decalage se voit : la double confirmation n'est plus due. */
    private const val IMAGE_GROS_ECART_MS = 150L

    /**
     * Loi d'asservissement : lissage, hysteresis et gain.
     *
     * Loi precedente (1.3.2-cible, `logs/tv-ecoute-tf1-0900.log` du 07/11 09:02-09:10) : corriger
     * la totalite de l'ecart mesure, un seul echantillon son faisant foi. Rendu mesure : 11
     * corrections en 9 min, par paires de signes opposes a 5 s d'intervalle (+37 puis -44, +51
     * puis -31, -32 puis +31). La mesure d'un echantillon bruit de +/-15 ms et la phase image
     * blipe (image -6 ms a 09:06:44 pour -37 ms d'habitude) : la boucle se corrigeait elle-meme.
     * Le reglage tenait (A8 clos) mais le son pompait. Rejeu de la loi par
     * `IA/tools/asservissement-sim.py` sur ce journal : 15 corrections et 907 ms de mouvement ;
     * la loi ci-dessous en rend 6 et 306 ms.
     *
     * - `AUTO_SYNC_SMOOTH_N` : moyenne des N dernieres mesures (une mesure par echantillon son,
     *   soit ~1 s) : un blip d'une seconde est dilue au lieu de declencher une correction.
     * - hysteresis (voir `armedSign`) : deux mesures lissees consecutives hors bande dans le meme
     *   sens avant d'agir, et une correction rearne l'attente.
     * - `AUTO_SYNC_GAIN_PERCENT` : corriger une fraction de l'ecart, pas tout l'ecart. C'est le
     *   reglage fin ; les 80 ms ne servent plus qu'a rattraper un trou.
     * - `IMAGE_CATCHUP_MS_PER_S` : plafond rapporte au debit, l'equivalent du
     *   `maxPlaybackRate: 1.1 / minPlaybackRate: 0.95` de Shaka Player cote Free (voir
     *   `IA/NOTES-oqee-bravia.md`, « Synchro de la version web Free TV »). 10 % = 100 ms d'image
     *   reprise par seconde de direct. La manoeuvre passe par le glissement (`MediaClock
     *   .stepSlip`) : c'est la cadence de l'image qui travaille, jamais la matiere du son. Un
     *   intervalle allonge par l'hysteresis n'achete donc pas un saut plus gros, et le plafond
     *   bridera si le pas est raccourci.
     */
    private const val AUTO_SYNC_SMOOTH_N = 3
    private const val AUTO_SYNC_GAIN_PERCENT = 60L
    private const val IMAGE_CATCHUP_MS_PER_S = 100L

    /** Un echantillon AAC = 1024 images son : environ une mesure par seconde. */
    private const val PHASE_EVERY = 25


    /**
     * Tampon de sortie (ms) demande a l'AudioTrack. Mesure du 05/12 (TF1, pid 9368) : la piste
     * faisait 100 ms (4 800 trames) et le systeme annoncait 14 sous-alimentations, 104 550 trames
     * perdues. La pompe audio prend parfois 5,5 s de temps mural pour poser 5 s de son (12 fois
     * en 6 min) : avec 100 ms de tampon la piste se vide, AudioFlinger recolle la tete de lecture
     * a l'ecriture suivante et le son reste derriere l'image jusqu'au zapping. Un tampon d'une
     * seconde absorbe ces paliers sans rien changer au decalage (la tete de lecture part du premier
     * echantillon pose a l'heure du direct, elle ne depend pas de la taille du tampon).
     */
    private const val AUDIO_TRACK_MS = 1_000L

    /**
     * Reglage a l'oreille : au plus ce decalage (ms) applique par ecriture, le reste reste en
     * attente pour les ecritures suivantes. Un echantillon son fait 42,7 ms (3 840 unites au
     * timescale 90 000) : passer 40 ms sur un seul echantillon, c'est une coupure. A 20 ms le
     * meme reglage est etale sur deux echantillons, a 1,5x le debit — deja la correction continue
     * que le lecteur officiel obtient en jouant la vitesse.
     */
    private const val SHIFT_BUDGET_MS = 20L

    /**
     * Garde-fou : un episode de rattrapage ne supprime pas plus de son que ce total. L'episode
     * est compte depuis l'ancre courante (`droppedBase`, remis a zero par un recalage) : mesure TF1
     * du 6 nov. 21:15, le budget global etait sature par un seul incident et les corrections
     * suivantes etaient refusees jusqu'a la fin de la session.
     */
    private const val SHIFT_DROP_TOTAL_MS = 3_000L

    /**
     * Au-dela de ce trou de son (ms) la pompe vide l'AudioTrack et reprend sa mesure a partir de
     * maintenant. Un trou d'un ou deux echantillons se rattrape en sautant du son ; un trou de
     * plusieurs secondes ne peut pas etre rattrape a -80 ms par correction (plafond de 3 000 ms
     * de son supprime) : le son reste derriere l'image jusqu'a la fin du film.
     */
    private const val REBASE_HOLE_MS = 800L

    /**
     * Filet de securite : quand le son mesure est derriere l'heure du direct au-dela de ce seuil,
     * l'auto-rattrapage (-80 ms tous les 4 s, plafonne a 3 000 ms de son supprime) ne rattrape
     * jamais : sur TF1 (6 nov. 21:15) il restait -143 ms apres 4 minutes. On vide alors
     * l'AudioTrack et la pompe repart de maintenant, comme apres un trou de son trop vieux.
     */
    private const val AUDIO_RESYNC_MS = 600L
    private const val RESYNC_COOLDOWN_MS = 20_000L
    private const val MAX_RESYNC = 5

    /**
     * Trou de sortie (ms) qu'on accepte sans rien dire. Ce seuil ne peut pas etre bas : la
     * mesure du contenu compte aussi les creneaux que la loi d'asservissement enleve
     * volontairement (85 ms de rattrapage sur le banc du 07/11 12:17) et le decodage coute
     * quelques dizaines de ms. Autour de 400 ms on ne parle plus de residue de regulation
     * mais d'un vrai manque de matiere, reste tres loin des 1,5 s qui se voient a l'oeil.
     */
    private const val CONTENT_GAP_LOG_MS = 400L
    private const val GAP_LOG_EVERY_MS = 15_000L

    /**
     * Trou de sortie au-dela duquel on vide l'AudioTrack et on recale la pompe a l'heure du
     * direct, comme apres un trou de son trop vieux (REBASE_HOLE_MS). Un manque de 1,5 s se
     * voit a l'oeil et ne se rattrape jamais a -20 ms par seconde de direct.
     */
    private const val CONTENT_RESYNC_MS = 1_500L
    private const val CONTENT_RESYNC_COOLDOWN_MS = 30_000L
    private const val MAX_CONTENT_RESYNC = 4
    private const val SOURCE_POLL_MS = 30L
    private const val INPUT_MS = 20_000L
    /**
     * Delai sans sortie audio avant de declarer le decodeur muet. Il remplace le compteur de
     * tentatives (150 tours a 20 ms d'attente = 3 s) : des que l'attente de sortie est
     * raccourcie dans les phases de rattrapage, un compteur de tours ne vaut plus rien en
     * temps reel.
     */
    private const val MUTE_MS = 4_000L
    /** attente de `dequeueOutputBuffer` en regime calme. */
    private const val OUTPUT_TIMEOUT_US = 20_000L
    /**
     * Attente de sortie avant la premiere sortie du decodeur. Ces 3 secondes d'image sans voix
     * a chaque
     * ouverture de chaine viennent de la (mesure 1.5.0, TF1 pid 23201). L'ancre est posee a
     * l'heure du direct alors que 5 fragments audio ont ete charges d'avance : la tete de file a
     * donc 3 113 ms de retard (18:38:44.810, « son en retard de 3113 ms : 1 echantillon trop
     * vieux »). Ces echantillons sont franchis un par tour de boucle, et chaque tour dormait
     * 20 ms : 141 echantillons en 2,92 s (18:38:44.810 -> 18:38:47.733), soit 6 016 ms de
     * contenu - les 5 973 ms du « son ignore » - pour 2,9 s d'horloge. Un echantillon vaut
     * 3 840 u a 90 000 soit 42,67 ms : absorber 3 113 ms de retard coute 77 echantillons, pas
     * 141, et 0,15 s d'horloge au lieu de 2,9 s. Le passage du format 24 kHz a 48 kHz (HE-AAC a
     * SBR implicite) n'est pas en cause : il suit de 30 ms la reprise du premier son frais.
     */
    private const val OUTPUT_PRIME_TIMEOUT_US = 1_000L
    /** Delai sans entree acceptee avant d'arreter l'essai (voir INPUT_TRIES, compteur). */
    private const val INPUT_STARVE_MS = 4_000L
    /**
     * Polls de pompage sans echantillon avant de declarer la file seche. Le poll est de 30 ms :
     * 100 tours font 3 s, moins qu'un creneau du direct (3,2 s). Mesure TF1 du 5 dec. (pid 15706)
     * a 16:03:27, 16:06:09, 16:08:44, 16:11:27 : la pompe declarait « plus d'echantillon arrive
     * apres 101 tentatives », l'essai se terminait, une nouvelle piste se creait et le son
     * reprenait 7,6 s plus tard (amorce differee) — une coupure de pres de 8 s toutes les
     * 2 min 40. 260 tours font 7,8 s, soit deux creneaux et demi (un creneau vaut 3,2 s) : de quoi laisser
     * passer une accalmie reseau sans casser l'essai ni recreeer une piste en plein direct.
     */
    private const val NO_DATA_TRIES = 260
    private const val INPUT_TRIES = 120

    /** En direct : relances du reglage gagnant, et relances quand la file etait simplement vide. */
    private const val MAX_LIVE_TRIES = 20
    private const val MAX_GAP_TRIES = 3

    /** Lots audio gardes apres une reprise : assez pour tenir l'horloge, pas plus (direct). */
    private const val KEEP_FRESH_BATCHES = 2

    /**
     * Echantillons audio servis a un essai, au fil de la file du producteur. Le premier lot est
     * mis de cote par [prime] : avant de configurer le decodeur il faut savoir si le contenu est
     * chiffre. Un echantillon deja retire peut etre repose ([stash]) quand le decodeur n'avait
     * pas de tampon d'entree libre.
     */
    private class BatchSource(
        private val feed: NativeDashFlow.BatchFeed<Fmp4.Sample>,
        seed: List<Fmp4.Sample>? = null,
    ) {
        private var batch: List<Fmp4.Sample>? = seed?.takeIf { it.isNotEmpty() }
        private var index = 0
        private var stashed: Fmp4.Sample? = null

        /** Segments du producteur pas encore pompes : la marge dont dispose la pompe. */
        val pending: Int get() = feed.pending

        /** Nul si aucun echantillon n'arrive ; sinon vrai quand le contenu est chiffre. */
        fun prime(timeoutMs: Long): Boolean? {
            while (true) {
                val held = batch
                if (held != null) {
                    return held.any { it.encryptedBytes > 0 }
                }
                val fresh = feed.poll(timeoutMs) ?: return null
                if (fresh.isNotEmpty()) {
                    batch = fresh
                }
            }
        }

        fun next(timeoutMs: Long): Fmp4.Sample? {
            val held = stashed
            if (held != null) {
                stashed = null
                return held
            }
            while (true) {
                val current = batch
                if (current != null && index < current.size) {
                    val sample = current[index]
                    index++
                    return sample
                }
                val fresh = feed.poll(timeoutMs) ?: return null
                if (fresh.isNotEmpty()) {
                    batch = fresh
                    index = 0
                }
            }
        }

        fun stash(sample: Fmp4.Sample) {
            stashed = sample
        }
    }

    /**
     * Cycle audio complet : recherche du couple decodeur / en-tete qui produit de la sortie, puis
     * pompe sur la file du producteur. En direct, le reglage gagnant est relance a chaque trou du
     * producteur en oubliant les lots pecher : on revient a l'heure du direct au lieu de debiter
     * le retard des essais.
     */
    fun run(
        representation: Mpd.Representation,
        initBytes: ByteArray,
        feed: NativeDashFlow.BatchFeed<Fmp4.Sample>,
        session: ByteArray,
        keepGoing: AtomicBoolean,
        maxRunMs: Long,
        live: Boolean = false,
        clock: MediaClock? = null,
        lateMs: Long = AUDIO_LATE_MS,
        autoSync: Boolean = false,
        /** Pose par le direct : passe a true quand le son est a l'heure du flux. */
        primed: AtomicBoolean? = null,
        /** Temps de flux (microsecondes) du premier echantillon pose, pour recaler l'ancre. */
        primedAt: AtomicLong? = null,
    ): Summary {
        // La pompe audio est celle qui ne doit jamais manquer de temps CPU : un palier de pompage
        // vide la piste et le son part derriere l'image (mesure 05/12). THREAD_PRIORITY_AUDIO la
        // place devant les threads de telechargement et de decodage video.
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            Log.i(TAG, "audio: priorite du thread de pompage reglee a " +
                "${android.os.Process.getThreadPriority(android.os.Process.myTid())}")
        } catch (t: Throwable) {
            Log.w(TAG, "audio: priorite du thread refusee (${t::class.java.simpleName})")
        }
        val init = Fmp4.parseInit(initBytes)
        val track = init.tracks.firstOrNull { it.isAudio }
        if (track == null) {
            Log.w(TAG, "audio: aucune piste audio dans le segment d'initialisation")
            return Summary(0, 0, 0, 0, "pas de piste audio")
        }
        Log.i(TAG, "audio: ${track.describe()} chiffre=${representation.kidHex != null} direct=$live")

        val kid = representation.kidHex?.let { NativeLicense.hexToBytes(it) }

        // Premier lot retire avant de choisir l'en-tete : sa duree reelle d'echantillon tranche
        // entre AAC-LC 24 kHz, AAC-LC 48 kHz et HE-AAC 48 kHz. Le lot est garde par la source.
        val seed = feed.poll(PRIME_MS)
        val sampleUnits = measuredUnits(seed)
        val configs = Fmp4.audioConfigs(track.audioConfig, representation.codecs, track.sampleRate,
            track.channelCount, sampleUnits, track.timescale)
        if (configs.isEmpty()) {
            Log.w(TAG, "audio: aucun AudioSpecificConfig exploitable")
            return Summary(0, 0, track.sampleRate, track.channelCount, "pas d'AAC")
        }

        val deadline = if (maxRunMs > 0) SystemClock.uptimeMillis() + maxRunMs else Long.MAX_VALUE
        var fed = 0
        var outputs = 0
        var rate = track.sampleRate
        var channels = track.channelCount
        var won = false
        var lastError: String? = null

        for (decoderName in DECODERS) {
            for (config in configs) {
                var tries = 0
                while (true) {
                    // Le lot ecarte pour trouver l'en-tete n'est rejoue que s'il est encore a
                    // l'heure du direct. Rejoue 2 min 40 plus tard il revient avec 163 s de
                    // retard (mesure 5 dec. ci-dessus) : la pompe jette ses 75 echantillons
                    // (« son ignore 3157 ms ») et la file repart du creneau en cours, d'ou
                    // l'amorce differee de 7,6 s. Sans lot rejoue, [prime] reprend le lot frais
                    // du producteur et la reprise ne coute plus rien d'audible.
                    val report = attempt(BatchSource(feed, freshSeed(seed, track.timescale, clock,
                            lateMs)), kid, track.timescale, session,
                        keepGoing, maxRunMs, config, decoderName, clock, lateMs, autoSync,
                        primed, primedAt)
                    tries++
                    Log.i(TAG, "audio: essai decodeur=${decoderName ?: "par defaut"} csd=${config.source} " +
                        "(${config.bytes.size} o, ${config.sampleRate} Hz / ${config.channelCount} canaux)" +
                        " -> ${report.describe()}")
                    fed += report.fed
                    outputs += report.outputs
                    if (report.sampleRate > 0) {
                        rate = report.sampleRate
                    }
                    if (report.channelCount > 0) {
                        channels = report.channelCount
                    }
                    lastError = report.error
                    val produced = report.outputs > 0
                    won = won || produced
                    if (!keepGoing.get()) {
                        return Summary(fed, outputs, rate, channels, if (won) null else lastError)
                    }
                    if (!produced && report.error != NO_DATA) {
                        break
                    }
                    if (!live) {
                        if (produced) {
                            return Summary(fed, outputs, rate, channels, null)
                        }
                        break
                    }
                    if (SystemClock.uptimeMillis() >= deadline) {
                        Log.w(TAG, "audio: fin du direct sur delai (tentatives=$tries)")
                        return Summary(fed, outputs, rate, channels, if (won) null else lastError)
                    }
                    if (tries >= (if (produced) MAX_LIVE_TRIES else MAX_GAP_TRIES)) {
                        Log.w(TAG, "audio: reglage abandonne apres $tries tentatives")
                        break
                    }
                    if (produced) {
                        feed.dropStale(KEEP_FRESH_BATCHES)
                        Log.i(TAG, "audio: reprise directe sur le reglage gagnant (tentative $tries)")
                    } else {
                        Log.i(TAG, "audio: file vide, nouvelle tentative (tentative $tries)")
                    }
                    Thread.sleep(300)
                }
            }
        }
        return Summary(fed, outputs, rate, channels, if (won) null else lastError ?: "audio non tente")
    }

    /**
     * Le lot ecarte pour le reglage, ou nul quand il est trop vieux pour etre rejoue. Avant
     * l'ancre (demarrage) l'ecart mesure est nul : le lot sert a trouver l'en-tete, on le garde.
     */
    private fun freshSeed(seed: List<Fmp4.Sample>?, timescale: Long, clock: MediaClock?,
                          lateMs: Long): List<Fmp4.Sample>? {
        if (seed == null || seed.isEmpty() || clock == null) {
            return seed
        }
        val ageMs = clock.lateness(clock.mediaUsOf(seed.last().units, timescale))
        if (ageMs > lateMs) {
            Log.i(TAG, "audio: lot de reglage ecarte (vieux de $ageMs ms, $lateMs ms toleres)")
            return null
        }
        return seed
    }

    /**
     * Duree moyenne d'un echantillon, mesuree sur les ecarts d'horodatage du lot (mediane des
     * ecarts positifs). 0 quand le lot ne permet pas de mesurer.
     */
    private fun measuredUnits(batch: List<Fmp4.Sample>?): Long {
        if (batch == null || batch.size < 3) {
            return 0L
        }
        val deltas = ArrayList<Long>()
        for (position in 1 until batch.size) {
            val delta = batch[position].units - batch[position - 1].units
            if (delta > 0) {
                deltas.add(delta)
            }
        }
        if (deltas.isEmpty()) {
            return 0L
        }
        deltas.sort()
        val median = deltas[deltas.size / 2]
        Log.i(TAG, "audio: duree mesuree d'un echantillon=$median u (min=${deltas.first()} " +
            "max=${deltas.last()} sur ${batch.size} echantillons)")
        return median
    }

    /**
     * Vider la piste puis la remettre en marche (pause -> flush -> flush -> play), comme le fait
     * Kodi dans ses deux points de remise a l'heure (git/xbmc/cores/AudioEngine/Sinks/
     * AESinkAUDIOTRACK.cpp:157 et :1109) : Android presente `flush()` comme `stop()` suivi de
     * `purge()`, le deconseille dans certains etats, et rend son effet dependant de l'appareil si
     * la piste est encore en train de jouer. Kodi fait deux flush parce que le premier laisse ce
     * que l'appareil n'a pas purge.
     *
     * L'echec reste local : une remise a l'heure ratee ne doit pas remonter au `catch (Throwable)`
     * de l'essai audio, qui couperait tout le son pour une simple calibration manquee.
     * Renvoie faux quand la piste n'a pas pu etre videe : le lecteur ne doit pas, dans ce cas,
     * recalculer ses bases de temps sur une tete de lecture qui n'a pas bouge.
     */
    private fun drainTrack(track: AudioTrack, reason: String): Boolean =
        try {
            track.pause()
            track.flush()
            track.flush()
            track.play()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "audio: piste videe impossible ($reason, ${t::class.java.simpleName} " +
                "${t.message}) : bases de temps conservees")
            false
        }

    /** Un essai complet (decodeur + AudioTrack + pompe). Ni cle ni echantillon ne sont journalises. */
    private fun attempt(
        source: BatchSource,
        kid: ByteArray?,
        timescale: Long,
        session: ByteArray,
        keepGoing: AtomicBoolean,
        maxRunMs: Long,
        config: Fmp4.AudioConfig,
        decoderName: String?,
        clock: MediaClock?,
        lateMs: Long,
        autoSync: Boolean,
        primed: AtomicBoolean?,
        primedAt: AtomicLong?,
    ): Summary {
        val asc = config.bytes
        var codec: MediaCodec? = null
        var audioTrack: AudioTrack? = null
        var fed = 0
        var outputs = 0
        var rate = if (config.sampleRate > 0) config.sampleRate else 48_000
        var channels = if (config.channelCount > 0) config.channelCount else 2
        var failure: String? = null
        try {
            val encrypted = source.prime(PRIME_MS)
            if (encrypted == null) {
                Log.w(TAG, "audio: aucun echantillon dans la file pendant ${PRIME_MS} ms")
                return Summary(0, 0, rate, channels, NO_DATA)
            }
            codec = if (decoderName == null) MediaCodec.createDecoderByType(MIME)
                else tryCreate(decoderName)
            if (codec == null) {
                Log.w(TAG, "audio: pas de decodeur $MIME (${decoderName ?: "par defaut"})")
                return Summary(0, 0, rate, channels, "pas de decodeur AAC")
            }
            val format = MediaFormat.createAudioFormat(MIME, rate, channels)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 128 * 1024)
            format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(asc))
            val crypto = if (encrypted && kid != null) MediaCrypto(WIDEVINE, session) else null
            codec.configure(format, null, crypto, 0)
            codec.start()
            Log.i(TAG, "audio: decodeur ${codec.name} configure ${rate} Hz / $channels canaux, " +
                (if (crypto != null) "session DRM" else "sans DRM") +
                (if (encrypted) " contenu chiffre" else " contenu clair"))

            val firstTrack = buildTrack(rate, channels)
            if (firstTrack == null) {
                Log.w(TAG, "audio: AudioTrack impossible a $rate Hz / $channels canaux")
                return Summary(0, 0, rate, channels, "AudioTrack impossible")
            }
            audioTrack = firstTrack
            firstTrack.play()
            // Les gardes d'essai sont des durees, pas des nombres de tours : l'attente de sortie
            // change selon que le decodeur a deja rendu quelque chose ou non.
            val startedAt = SystemClock.uptimeMillis()
            var lastFedAt = startedAt

            val info = MediaCodec.BufferInfo()
            val cryptoInfo = MediaCodec.CryptoInfo()
            val deadline = if (maxRunMs > 0) SystemClock.uptimeMillis() + maxRunMs else Long.MAX_VALUE
            var unitsBase = -1L
            // Son plus vieux que le direct : compteurs du rattrapage, comme l'image en retard.
            var staleSamples = 0L
            var staleFromUs = -1L
            var staleToUs = -1L
            var idleOut = 0
            var lastNudgeMs = 0L
            var autoNudges = 0
            // Moyenne glissante de l'ecart a la visee, et sens de la derniere mesure hors bande
            // (hysteresis) : voir AUTO_SYNC_SMOOTH_N. Long.MIN_VALUE = case non remplie.
            val ecartHistory = LongArray(AUTO_SYNC_SMOOTH_N) { Long.MIN_VALUE }
            var ecartSlot = 0
            var armedSign = 0L
            var lastTargetMs = Long.MIN_VALUE
            var inputStarved = 0
            var noData = 0
            // Phase audio : l'instant mural ou le premier echantillon doit sortir de l'AudioTrack,
            // calcule sur l'horloge commune. Sert aussi a mesurer l'ecart reel son/image.
            var phaseMs = -1L
            var phaseDone = false
            var droppedMs = 0L
            var silencedMs = 0L
            // Apres une recalibration (AudioTrack vide), la mesure repart de zero : les totaux
            // restent connus pour le bilan, mais l'ecart percu ne doit rien aux rattrapages
            // d'avant le trou.
            var droppedBase = 0L
            var silencedBase = 0L
            var playedBase = 0L
            var rebases = 0
            var resyncs = 0
            var lastResyncMs = 0L
            var silence = ByteArray(0)
            // Contenu vraiment pose sur la sortie, en temps de flux : la tete de lecture,
            // elle, avance meme quand la pompe n'a rien a offrir. Les trous du direct (son
            // trop vieux jete par la pompe, creneaux laisses de cote par le producteur) sont
            // comptes avec lui : sans eux le contenu pose paraitrait plus vieux qu'il n'est.
            var contentFrames = 0L
            var staleHoleMs = 0L
            var staleHoleBase = 0L
            var producerGapBase = 0L
            var contentResyncs = 0
            var lastContentResyncMs = 0L
            var lastGapLogMs = 0L

            /**
             * Remise a zero de la loi d'asservissement apres une discontinuite : reglage a
             * l'oreille, piste videe par une remise a l'heure du direct, trou du direct. Les
             * mesures lissees d'avant ne decrisent plus rien, et la prochaine correction doit
             * etre confirmee deux fois avant d'etre posee.
             */
            fun resetSyncWindow() {
                for (index in ecartHistory.indices) {
                    ecartHistory[index] = Long.MIN_VALUE
                }
                ecartSlot = 0
                armedSign = 0L
                lastNudgeMs = SystemClock.uptimeMillis()
            }

            /**
             * Repartir a zero cote mesure : la piste est videe, la tete de lecture et le
             * contenu pose n'ont plus rien a voir avec ce qui precede. Toutes les bases
             * suivent ensemble, sinon un rattrapage deja solde repartirait en pleine mesure.
             */
            fun recalibrateMeasures(track: AudioTrack) {
                playedBase = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                droppedBase = droppedMs
                silencedBase = silencedMs
                contentFrames = 0L
                staleHoleBase = staleHoleMs
                if (clock != null) {
                    producerGapBase = clock.producerGapTotalMs
                }
                phaseMs = SystemClock.uptimeMillis()
                resetSyncWindow()
            }

            // L'echantillon est retire de la file avant le tampon d'entree : si le decodeur n'a
            // rien a offrir, l'echantillon est repose (il ne doit pas etre perdu en direct).
            while (keepGoing.get()) {
                val sample = source.next(SOURCE_POLL_MS)
                val staleMs = if (sample == null || clock == null) Long.MIN_VALUE else
                    clock.lateness(clock.mediaUsOf(sample.units, timescale))
                // Avant le premier echantillon joue : exiger qu'il tombe sur la premiere image.
                val tolerance = if (unitsBase < 0) minOf(lateMs, PRIME_LATE_MS) else lateMs
                if (sample != null && staleMs > tolerance) {
                    // Comme l'image trop vieille n'est pas affichee : un fragment audio plus
                    // vieux que le direct est ignore. Sans ce garde-fou, un producteur qui
                    // reprend en arriere fait trainer le son de plusieurs secondes.
                    staleSamples++
                    val contentUs = clock?.mediaUsOf(sample.units, timescale) ?: 0L
                    if (staleFromUs < 0) {
                        staleFromUs = contentUs
                    }
                    staleToUs = contentUs
                    if (staleSamples == 1L || staleSamples % 100L == 0L) {
                        Log.i(TAG, "audio: son en retard de $staleMs ms : $staleSamples " +
                            "echantillons trop vieux (le direct est passe devant)")
                    }
                } else if (sample != null) {
                    // MediaCodec rend l'entree uniquement quand elle est remplit : un echantillon
                    // ecarte ou absent ne doit jamais « prendre » un tampon, sinon le pool se vide
                    // et la pompe s'arrete (entree refusee, plus aucun son). Android 7 n'a pas
                    // releaseInputBuffer : on ne dequeue donc qu'avec un echantillon en main.
                    val inputIndex = codec.dequeueInputBuffer(INPUT_MS)
                    if (inputIndex < 0) {
                        inputStarved++
                        source.stash(sample)
                    } else {
                        inputStarved = 0
                        if (staleSamples > 0) {
                            val holeMs = (staleToUs - staleFromUs) / 1_000
                            staleHoleMs += holeMs
                            clock?.noteContentDropped(holeMs, "$staleSamples echantillons trop vieux")
                            Log.i(TAG, "audio: son ignore $holeMs ms en $staleSamples " +
                                "echantillons (rattrapage a l'heure du direct)")
                            if (holeMs >= REBASE_HOLE_MS && phaseMs > 0) {
                                // Ce qui est deja ecrit dans l'AudioTrack serait joue en retard :
                                // on vide la file de l'AudioTrack et la mesure repart d'ici.
                                val track = audioTrack
                                if (track != null && drainTrack(track, "trou $holeMs ms")) {
                                    rebases++
                                    recalibrateMeasures(track)
                                    clock?.noteTrackPurged("trou $holeMs ms")
                                    Log.w(TAG, "audio: AudioTrack vide et pompe recalibree " +
                                        "($rebases fois, trou $holeMs ms, " +
                                        "${staleSamples} echantillons jetes)")
                                }
                            }
                            staleSamples = 0L
                            staleFromUs = -1L
                        }
                        val buffer = codec.getInputBuffer(inputIndex)
                        if (buffer == null) {
                            Log.w(TAG, "audio: tampon d'entree nul a l'index $inputIndex : arret")
                            break
                        }
                        if (unitsBase < 0) {
                            unitsBase = sample.units
                            if (clock != null && clock.awaitAnchor(ANCHOR_WAIT_MS)) {
                                val contentUs = clock.mediaUsOf(sample.units, timescale)
                                phaseMs = clock.wallFor(contentUs, clock.audioOffset)
                                Log.i(TAG, "audio: premier son a " +
                                    (contentUs - clock.mediaUsNow()) / 1_000 + " ms du temps du flux, " +
                                    "amorce dans " + (phaseMs - SystemClock.uptimeMillis()) + " ms")
                            } else {
                                Log.w(TAG, "audio: pas d'ancre d'horloge : l'audio se cale chez lui")
                            }
                        }
                        buffer.clear()
                        buffer.put(sample.data)
                        val pts = (sample.units - unitsBase) * 1_000_000L / timescale
                        if (crypto != null && kid != null) {
                            cryptoInfo.numSubSamples = 1
                            cryptoInfo.numBytesOfClearData =
                                intArrayOf(sample.clearBytes.coerceIn(0, sample.data.size))
                            cryptoInfo.numBytesOfEncryptedData =
                                intArrayOf(sample.encryptedBytes.coerceIn(0, sample.data.size))
                            cryptoInfo.key = kid
                            cryptoInfo.iv = sample.iv
                            cryptoInfo.mode = 1
                            codec.queueSecureInputBuffer(inputIndex, 0, cryptoInfo, pts, 0)
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, sample.data.size, pts, 0)
                        }
                        fed++
                        lastFedAt = SystemClock.uptimeMillis()
                    }
                } else {
                    noData++
                }

                // Avant la premiere sortie, la pompe ne doit pas dormir 20 ms par echantillon
                // ecarte : ces 141 tours font la totalite des 2,9 s d'image sans voix a
                // l'ouverture de la chaine. A 1 ms, le meme chemin se fait en 0,15 s.
                // Volontairement limite a l'amorce : ecarter plus vite des echantillons perimes
                // en plein direct viderait d'un coup la reserve du producteur, qui est precisement
                // ce qui a rendu la 1.5.0 stable (2 creneaux en permanence, 0 derive en 1 h).
                val catchingUp = outputs == 0
                val out = codec.dequeueOutputBuffer(info,
                    if (catchingUp) OUTPUT_PRIME_TIMEOUT_US else OUTPUT_TIMEOUT_US)
                when {
                    out >= 0 -> {
                        idleOut = 0
                        val pcm = codec.getOutputBuffer(out)
                        val player = audioTrack
                        if (pcm != null && player != null && info.size > 0) {
                            if (!phaseDone && phaseMs > 0) {
                                phaseDone = true
                                // Le son est reellement pose a l'heure du direct : le direct peut
                                // laisser la pompe video rendre sa premiere image (voir gateAudio).
                                primedAt?.set(clock?.mediaUsNow() ?: 0L)
                                primed?.set(true)
                                // Le son repart de l'heure du flux : la latence consentie avant
                                // cette amorce est soldee d'office (la garder ferait croire que le
                                // son court devant l'image, et l'asservissement jetterait du son).
                                clock?.resetSlip("amorce audio")
                                val wait = phaseMs - SystemClock.uptimeMillis()
                                if (wait > 0) {
                                    Log.i(TAG, "audio: amorce differee de $wait ms (heure du direct)")
                                    Thread.sleep(minOf(wait, PHASE_WAIT_MAX_MS))
                                } else if (-wait > PHASE_LOG_MS) {
                                    Log.w(TAG, "audio: amorce deja en retard de ${-wait} ms")
                                }
                            }
                            // Copie explicite : AudioTrack.write(ByteBuffer, offset, ...) ne definit
                            // pas l'offset par rapport a la position, on sort les octets du tampon.
                            val bytes = ByteArray(info.size)
                            pcm.position(info.offset)
                            pcm.get(bytes)
                            // Reglage a l'oreille (telecommande) : un decalage en attente est
                            // applique ici. Positif = silence insere, le son est retarde ;
                            // negatif = tete du tampon ignoree, le son est avance.
                            val shift = clock?.takeAudioShift(SHIFT_BUDGET_MS) ?: 0L
                            val payload = if (shift < 0) {
                                val skip = ((-shift) * rate / 1000L * channels * 2L).toInt()
                                    .coerceIn(0, bytes.size)
                                if (droppedMs - droppedBase - shift <= SHIFT_DROP_TOTAL_MS && skip > 0) {
                                    droppedMs += skip * 1000L / (rate * channels * 2L)
                                    bytes.copyOfRange(skip, bytes.size)
                                } else {
                                    Log.w(TAG, "audio: decalage avance refuse (deja $droppedMs ms ignores)")
                                    bytes
                                }
                            } else {
                                bytes
                            }
                            if (payload.isNotEmpty()) {
                                val written = player.write(payload, 0, payload.size,
                                    AudioTrack.WRITE_BLOCKING)
                                if (written > 0) {
                                    // Seul le contenu fait avancer le temps de flux pose :
                                    // les silences inseres sont comptes a part (silencedMs).
                                    contentFrames += written.toLong() / (channels * 2L)
                                }
                                if (written < 0) {
                                    Log.w(TAG, "audio: AudioTrack.write a repondu $written a la sortie $outputs")
                                }
                            }
                            if (shift > 0) {
                                val needed = (shift * rate * channels * 2L / 1000L).toInt()
                                if (silence.size < needed) {
                                    silence = ByteArray(needed)
                                }
                                val padded = player.write(silence, 0, needed, AudioTrack.WRITE_BLOCKING)
                                if (padded < 0) {
                                    Log.w(TAG, "audio: silence de $shift ms refuse ($padded)")
                                } else {
                                    silencedMs += shift
                                    Log.i(TAG, "audio: silence de $shift ms insere (total $silencedMs ms)")
                                }
                            }
                            if (shift < 0 && payload.size != bytes.size) {
                                Log.i(TAG, "audio: $droppedMs ms de son ignores au total")
                            }
                        }
                        outputs++
                        val playing = audioTrack
                        if (phaseMs > 0 && outputs % PHASE_EVERY == 0 && playing != null) {
                            // Ce que l'AudioTrack a vraiment joue compare a ce qu'il devrait jouer
                            // a l'heure du direct : ecart positif = le son court devant l'image.
                            val played = playing.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            val playedMs = (played - playedBase) * 1_000L / rate
                            val expectedMs = SystemClock.uptimeMillis() - phaseMs
                            val drift = playedMs - expectedMs
                            // La tete de lecture ne suit plus le contenu quand du silence a ete insere
                            // ou du son ignore : l'ecart percu a l'ecran est l'ecart mesure corrige.
                            val perceived = drift + (droppedMs - droppedBase) -
                                (silencedMs - silencedBase)
                            clock?.noteAudioPhase(perceived)
                            // La cible n'est pas l'heure du direct mais l'image : l'ecran est
                            // lui-meme un peu en avance. Corriger l'ecart son - image ramene le
                            // labial vers 0 au lieu de le laisser a la bande morte.
                            // Le son est la reference, l'image la variable d'ajustement : `son`
                            // est l'avance du son sur l'heure du direct, `imagePhase` le retard
                            // reel de l'image affichee (glissement applique compris, mesure par la
                            // pompe image au moment ou elle rend le tampon). Leur somme est
                            // l'ecart percu a l'ecran : c'est elle que la loi ramene a la visee.
                            val son = perceived
                            val imagePhase = clock?.videoPhaseMs?.takeIf { it != Long.MIN_VALUE } ?: 0L
                            val labial = son + imagePhase
                            // Le contenu vraiment pose sur la sortie, en temps de flux : silences
                            // exclus, son trop vieux jete et creneaux laisses de cote par le
                            // producteur compris. Seule cette mesure voit la sortie tourner dans
                            // le vide : la tete de lecture, elle, avance a l'heure qu'il est.
                            val holesMs = (droppedMs - droppedBase) + (staleHoleMs - staleHoleBase) +
                                (clock?.let { it.producerGapTotalMs - producerGapBase } ?: 0L)
                            val mediaMs = contentFrames * 1_000L / rate + holesMs
                            val gapMs = expectedMs - mediaMs
                            clock?.noteAudioContent(mediaMs, maxOf(gapMs, 0L))
                            if (gapMs > CONTENT_GAP_LOG_MS &&
                                SystemClock.uptimeMillis() - lastGapLogMs >= GAP_LOG_EVERY_MS
                            ) {
                                lastGapLogMs = SystemClock.uptimeMillis()
                                Log.w(TAG, "audio: la sortie a joue $gapMs ms sans matiere " +
                                    "(tete $playedMs ms, contenu pose $mediaMs ms, image " +
                                    "$imagePhase ms, entrees $fed, sorties $outputs) : le son " +
                                    "est derriere l'heure du direct d'autant, et la phase " +
                                    "mesuree ne le voit pas")
                            }
                            var resynchroniseParPhase = false
                            // Le filet brutal ne joue que sur ce que l'oeil et l'oreille jugent
                            // ensemble : l'ecart son-image (labial). Un retard a l'heure du direct
                            // n'est qu'une latence qui derive : il ne s'entend pas, alors que
                            // vider l'AudioTrack pour le rattraper coupait le son tous les
                            // 2 min 40 (TF1 du 05/12 a 16:03:24 : son -624 ms, labial -183 ms,
                            // piste videe puis 7,6 s de silence). Il ne joue que si l'image n'a
                            // plus aucun jeu dans le sens qui arrangerait les choses.
                            val imageSansJeu = if (labial < 0L) (clock?.slipSature ?: true)
                                else (clock?.slipPlancher ?: true)
                            val labialHorsBande = labial <= -AUDIO_RESYNC_MS ||
                                labial >= AUDIO_RESYNC_MS
                            if (labialHorsBande && imageSansJeu && resyncs < MAX_RESYNC &&
                                SystemClock.uptimeMillis() - lastResyncMs >= RESYNC_COOLDOWN_MS
                            ) {
                                // Le decalage en attente est obsolete : le conserver insererait du
                                // silence supplementaire juste apres la remise a l'heure.
                                lastResyncMs = SystemClock.uptimeMillis()
                                resyncs++
                                resynchroniseParPhase = true
                                clock?.discardPendingShift("resynchronisation $resyncs")
                                if (drainTrack(playing, "resynchronisation $resyncs")) {
                                    recalibrateMeasures(playing)
                                    clock?.noteTrackPurged("labial $labial ms, son $son ms")
                                    clock?.resetSlip("resynchronisation $resyncs")
                                    Log.w(TAG, "audio: labial $labial ms (son $son ms, image " +
                                        "$imagePhase ms) : AudioTrack vide et pompe recalibree " +
                                        "(resynchronisation $resyncs)")
                                }
                            }
                            // Filet identique sur la mesure de contenu : 1,5 s de matiere en
                            // retard se voit a l'oeil et ne se rattrape pas a -20 ms par seconde
                            // de direct. Vider la piste et repartir de l'heure du direct est le
                            // seul rattrapage qui tienne (meme recette qu'apres un trou de son).
                            if (!resynchroniseParPhase && gapMs >= CONTENT_RESYNC_MS &&
                                contentResyncs < MAX_CONTENT_RESYNC &&
                                SystemClock.uptimeMillis() - lastContentResyncMs >= CONTENT_RESYNC_COOLDOWN_MS
                            ) {
                                lastContentResyncMs = SystemClock.uptimeMillis()
                                contentResyncs++
                                clock?.discardPendingShift("recalage contenu $contentResyncs")
                                if (drainTrack(playing, "son manque $gapMs ms")) {
                                    recalibrateMeasures(playing)
                                    clock?.noteTrackPurged("son manque $gapMs ms")
                                    clock?.resetSlip("recalage contenu $contentResyncs")
                                    Log.w(TAG, "audio: $gapMs ms de sortie joues sans matiere " +
                                        "(contenu pose $mediaMs ms pour $expectedMs ms de direct) : " +
                                        "AudioTrack vide et pompe recalee (recalage contenu " +
                                        "$contentResyncs)")
                                }
                            }
                            // La bande morte est mesuree autour de la visee, pas autour de 0 :
                            // un reglage a l'oreille (Page + / Page -) est une visee, pas une faute
                            // a corriger. Voir MediaClock.labialTargetMs.
                            val cible = clock?.labialTargetMs ?: 0L
                            val ecart = if (clock != null) clock.labialError() else labial
                            if (cible != lastTargetMs) {
                                // L'utilisateur vient de regler a l'oreille (Page + / Page -) : la
                                // visee a bouge, les mesures lissees d'avant ne decrisent plus rien.
                                // Sans cette remise a zero la fenetre de lissage melangerait l'avant
                                // et l'apres l'appui, et l'asservissement corrigerait le reglage
                                // pendant 2-3 s (vu en rejeu : +39 puis +36 puis -29 ms autour d'un
                                // 3 x Page -).
                                lastTargetMs = cible
                                resetSyncWindow()
                            }
                            ecartHistory[ecartSlot] = ecart
                            ecartSlot = (ecartSlot + 1) % AUTO_SYNC_SMOOTH_N
                            var ecartVus = 0
                            var ecartTotal = 0L
                            for (value in ecartHistory) {
                                if (value != Long.MIN_VALUE) {
                                    ecartVus++
                                    ecartTotal += value
                                }
                            }
                            val lisse = if (ecartVus == 0) ecart else ecartTotal / ecartVus
                            val sens = when {
                                lisse > 0L -> 1L
                                lisse < 0L -> -1L
                                else -> 0L
                            }
                            val elapsedMs = SystemClock.uptimeMillis() - lastNudgeMs
                            val gros = kotlin.math.abs(lisse) > IMAGE_GROS_ECART_MS
                            val pas = if (gros) IMAGE_STEP_MS else AUTO_SYNC_STEP_MS
                            if (kotlin.math.abs(lisse) <= AUTO_SYNC_DEAD_MS) {
                                // Dans la bande morte autour de la visee : on repart a zero, la
                                // prochaine correction devra etre confirme deux fois.
                                armedSign = 0L
                            } else if (armedSign != sens && !gros) {
                                // Premiere mesure lissee hors bande dans ce sens : on attend la
                                // suivante avant de bouger l'image. Un ecart deja visible n'a pas
                                // a attendre une seconde confirmation.
                                armedSign = sens
                            } else if (autoSync && clock != null && elapsedMs > pas) {
                                val plafond = minOf(
                                    IMAGE_NUDGE_MS,
                                    IMAGE_CATCHUP_MS_PER_S * elapsedMs / 1_000L
                                )
                                val nudge = (lisse * AUTO_SYNC_GAIN_PERCENT / 100L)
                                    .coerceIn(-plafond, plafond)
                                armedSign = 0L
                                lastNudgeMs = SystemClock.uptimeMillis()
                                autoNudges++
                                // Sens : labial positif = le son court devant l'image, donc c'est
                                // l'image qu'il faut AVANCER (glissement negatif). Le son n'est
                                // jamais touche : la 1.4.4 Inserait 393 ms de silence en 20 s de
                                // direct (TF1, pid 12627) pour un ecart de 440 ms — entendu.
                                Log.i(TAG, "audio: rattrapage sur l'image ${-nudge} ms " +
                                    "(labial $labial ms cible $cible ms, son $son ms " +
                                    "image $imagePhase ms, correction n$autoNudges) " +
                                    "lisse $lisse ms sur $ecartVus mesures, plafond $plafond ms, " +
                                    "file ${clock.videoMarginMs} ms")
                                clock.requestSlip(-nudge, clock.videoMarginMs,
                                    "labial $labial ms, son $son ms, image $imagePhase ms")
                            }
                            if (outputs % PHASE_LOG_EVERY == 0) {
                                Log.i(TAG, "audio: phase direct son $son ms " +
                                    (if (son > 0) "devant" else "derriere") + " l'image " +
                                    "(joue $playedMs ms, attendu $expectedMs ms, contenu pose " +
                                    "$mediaMs ms, manque $gapMs ms, decodeur $rate Hz, " +
                                    "piste ${playing.sampleRate} Hz, rattrapage applique " +
                                    "${droppedMs - silencedMs} ms, file ${source.pending} entrees " +
                                    "$fed sorties $outputs attente entree $inputStarved attente " +
                                    "sortie $idleOut sans echantillon $noData)")
                            }
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            codec.releaseOutputBuffer(out, false)
                            break
                        }
                        codec.releaseOutputBuffer(out, false)
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleOut = 0
                        val fresh = codec.outputFormat
                        val newRate = tryGetInt(fresh, MediaFormat.KEY_SAMPLE_RATE) ?: rate
                        val newChannels = tryGetInt(fresh, MediaFormat.KEY_CHANNEL_COUNT) ?: channels
                        Log.i(TAG, "audio: format de sortie $fresh")
                        if (newRate != rate || newChannels != channels) {
                            rate = newRate
                            channels = newChannels
                            val previous = audioTrack
                            if (previous != null) {
                                try {
                                    previous.stop()
                                } catch (_: Throwable) {
                                }
                                previous.release()
                            }
                            val replacement = buildTrack(rate, channels)
                            if (replacement == null) {
                                audioTrack = null
                                failure = "AudioTrack impossible a $rate Hz / $channels canaux"
                                break
                            }
                            audioTrack = replacement
                            replacement.play()
                            // Une piste qui change de rythme remet la mesure a zero : ce qui a
                            // ete joue a l'ancien rythme n'est plus comparable a la nouvelle tete
                            // de lecture, et le contenu pose serait compte a un faux prix.
                            recalibrateMeasures(replacement)
                            Log.i(TAG, "audio: nouvelle piste a $rate Hz / $channels canaux, " +
                                "mesure recalee")
                        }
                    }
                    else -> idleOut++
                }

                val muteMs = SystemClock.uptimeMillis() - startedAt
                if (outputs == 0 && muteMs > MUTE_MS) {
                    Log.w(TAG, "audio: aucune sortie apres $muteMs ms ($idleOut tentatives, " +
                        "$fed entrees placees) : decodeur muet")
                    failure = "decodeur muet"
                    break
                }
                // Idem cote entree : un decodeur qui garde ses tampons pendant qu'il digere le
                // calage n'est pas un decodeur refuse. En attente courte, 120 tours ne valent
                // plus 2,4 s mais 0,12 s : sans cette duree, le reglage gagnant aurait ete jete
                // avant sa premiere sortie.
                val starveMs = SystemClock.uptimeMillis() - lastFedAt
                if (inputStarved > INPUT_TRIES && starveMs > INPUT_STARVE_MS) {
                    Log.w(TAG, "audio: entree refusee $inputStarved fois de suite pendant " +
                        "$starveMs ms : arret")
                    failure = "entree refusee"
                    break
                }
                if (noData > NO_DATA_TRIES) {
                    if (outputs > 0) {
                        Log.i(TAG, "audio: plus d'echantillon arrive apres $noData tentatives")
                    } else {
                        Log.w(TAG, "audio: aucun echantillon arrive apres $noData tentatives")
                        failure = NO_DATA
                    }
                    break
                }
                if (SystemClock.uptimeMillis() > deadline) {
                    Log.w(TAG, "audio: fin sur timeout")
                    failure = "fin sur timeout"
                    break
                }
            }
        } catch (e: MediaCodec.CryptoException) {
            failure = "CryptoException ${NativeDashFlow.cryptoCodes(e)}"
            Log.e(TAG, "audio: dechiffrement refuse : ${e.message} codes=" +
                NativeDashFlow.cryptoCodes(e))
        } catch (e: MediaCodec.CodecException) {
            failure = "CodecException ${e.errorCode}"
            Log.e(TAG, "audio: decodeur en erreur code=${e.errorCode} " +
                "recuperable=${e.isRecoverable} diagnostic=${e.diagnosticInfo}")
        } catch (t: Throwable) {
            failure = "${t::class.java.simpleName} ${t.message}"
            Log.e(TAG, "audio: echec ${t::class.java.simpleName} : ${t.message}")
        } finally {
            try {
                audioTrack?.let {
                    it.stop()
                    it.release()
                }
            } catch (_: Throwable) {
            }
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            Log.i(TAG, "audio: entrees=$fed sorties=$outputs echantillons audio restants")
        }
        return Summary(fed, outputs, rate, channels, failure)
    }

    private fun tryCreate(name: String): MediaCodec? =
        try {
            MediaCodec.createByCodecName(name)
        } catch (t: Throwable) {
            Log.w(TAG, "audio: decodeur $name indisponible : ${t.message}")
            null
        }

    /** Petit tampon (~100 ms) pour que l'ecriture bloque et tienne l'horloge de lecture. */
    private fun buildTrack(sampleRate: Int, channelCount: Int): AudioTrack? {
        val mask = when (channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }
        return try {
            val min = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val target = (sampleRate.toLong() * channelCount * 2 * AUDIO_TRACK_MS / 1_000)
                .toInt()
            val buffer = maxOf(if (min > 0) min else target, target)
            val built = AudioTrack.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(mask)
                        .build(),
                )
                .setBufferSizeInBytes(buffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .build()
            val granted = built.bufferSizeInFrames
            Log.i(TAG, "audio: piste de $granted trames, soit ${granted * 1000 / sampleRate} ms " +
                "(demande $buffer octets, minimum $min)")
            built
        } catch (t: Throwable) {
            Log.w(TAG, "audio: AudioTrack.Builder refuse $sampleRate Hz / $channelCount canaux " +
                "(${t::class.java.simpleName})")
            null
        }
    }

    private fun tryGetInt(format: MediaFormat, key: String): Int? =
        try {
            if (format.containsKey(key)) format.getInteger(key) else null
        } catch (_: Throwable) {
            null
        }
}
