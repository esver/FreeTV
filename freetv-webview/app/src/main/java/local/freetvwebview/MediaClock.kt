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

import android.os.SystemClock
import android.util.Log

/**
 * Horloge unique du direct, partagee par la pompe video et la pompe audio.
 *
 * Les manifestes OQEE utilisent availabilityStartTime 1970 et une timescale de 90 000 : le
 * temps de presentation d'un echantillon est donc une heure murale. Mesure sur M6 (613) :
 * la timeline audio commence a 161447989539116, la video a 161447989478130, soit 60 986 unites
 * = 678 ms d'ecart. Caler chaque pompe sur son propre premier echantillon decale donc le son
 * d'autant par rapport a l'image : c'est le decalage constate a l'ecran.
 *
 * L'ancre est prise une fois (premier arrive) et associe une valeur de timeline a un instant
 * mural. Video et audio partagent la meme echelle : une seule ancre suffit a les synchroniser,
 * quel que soit l'ordre de demarrage ou un changement de fragment.
 *
 * Le objet porte aussi les MESURES du banc (ecart son/image, ecart image) et le decalage
 * audio regle a la telecommande : c'est ce que le bandeau affiche, et ce que phase.py relit.
 *
 * Aucun jeton, aucune cle, aucun echantillon n'est journalise.
 */
class MediaClock(
    /** Decalage manuel de la sortie audio (ms) : regle a la telecommande, memorise par chaine. */
    @Volatile var audioOffsetMs: Long = 0,
    /** `media` : les deux pompes suivent la meme heure de flux. `libre` : l'audio se cale chez lui. */
    val mode: String = MODE_MEDIA,
) {

    companion object {
        private const val TAG = "FreeTvWebView"
        /** Synchro par temps de flux absolu (reglage par defaut). */
        const val MODE_MEDIA = "media"
        /** Synchro d'avant le correctif : chaque pompe part de son premier echantillon. */
        const val MODE_FREE = "libre"

        fun modeOf(value: String?): String =
            if (value != null && value.trim().lowercase() in setOf("libre", "free", "ancien", "none"))
                MODE_FREE else MODE_MEDIA

        private const val UNMEASURED = Long.MIN_VALUE

        /**
         * Rampe du glissement (ms d'image decalee par seconde murale). 100 ms/s = 10 % de
         * variation de cadence, le meme ordre que le maxPlaybackRate 1.1 que Shaka (la version
         * web Free) s'autorise ; a 25 images/s cela fait 4 ms de cadence par image, invisible.
         */
        private const val SLIP_RAMPE_MS_PAR_S = 100L

        /**
         * Avance maximum de l'image. La marge de la file video borne deja cette avance (voir
         * requestSlip : marge - SLIP_MARGE_PLANCHER_MS), ce chiffre n'est donc qu'un garde-fou.
         * Releve 1.4.6-coussin du 05/12 a 16:44:29 (pid 17594) : labial +633 ms, consigne
         * bloquee a -600 ms alors que la file comptait 6 400 ms. L'image avait le jeu de
         * rattraper l'ecart sans toucher au son ; seul le plafond de 600 ms l'en empechait.
         */
        private const val SLIP_AVANCE_MAX_MS = 2_500L

        /** Retard maximum consenti a l'image sur un direct. */
        private const val SLIP_RETARD_MAX_MS = 2_500L

        /** Jeu laisse sous la file video : en avancant, l'image ne doit jamais la racler. */
        private const val SLIP_MARGE_PLANCHER_MS = 1_500L

        /** Seuil d'alerte du contenu audio passe sans etre joue (ms). */
        private const val ALARM_CONTENU_MS = 250L
    }

    @Volatile private var mediaBaseUs: Long = -1L
    @Volatile private var wallBaseMs: Long = 0L

    /** Ce que l'AudioTrack a vraiment joue par rapport a l'heure du direct (positif = en avance). */
    @Volatile var audioPhaseMs: Long = UNMEASURED
        private set

    /** Ce que l'ecran a affiche par rapport a cette meme heure (positif = en retard). */
    @Volatile var videoPhaseMs: Long = UNMEASURED
        private set

    /** Dernier ecart labial estime (positif = le son court devant l'image). */
    @Volatile var labialMs: Long = UNMEASURED
        private set

    /**
     * Glissement de l'image (ms) : latence de presentation consentie ou reprise quand le son et
     * l'image ne sont plus d'accord. Le son ne se coupe pas (un trou de 20 ms s'entend, une image
     * deplacee de 20 ms ne se voit pas) : c'est donc l'image qui bouge. Positif = l'image est
     * retardee d'autant, negatif = elle est avancee. La pompe video ajoute ce montant a l'heure
     * d'affichage de chaque image.
     *
     * La consigne (slipCibleMs) est demandee par l'asservissement ; l'application (slipMs) se
     * fait par paliers dans stepSlip, car 400 ms d'un coup se voient a l'ecran et 400 ms etaies
     * sur 4 s non. Les mesures de phase sont prises sur l'image reellement affichee : labial
     * (son en avance + image en retard) incorpore donc le glissement en cours, la boucle voit
     * l'effet de sa manoeuvre et s'arrete des que l'ecart a disparu.
     *
     * Mesure du 05/12 (TF1, pid 12627) : le glissement etait solde deux fois, une fois dans la
     * mesure audio et une fois dans la mesure video, si bien que labial ne bougeait pas d'un
     * poil quand l'image etait retardee. La consigne ne faisait donc que monter (600 ms en 5 s)
     * et l'asservissement compensait le reste en inserant du silence : 393 ms de trous de son
     * en 20 s, tres largement audibles.
     */
    private val slipMs = java.util.concurrent.atomic.AtomicLong(0L)

    /** Consigne demandee par l'asservissement ; `slipMs` l'atteint par paliers. */
    private val slipCibleMs = java.util.concurrent.atomic.AtomicLong(0L)

    /** Instant du dernier pas de rampe : le debit se mesure sur le temps mural. */
    private var slipPasAtMs = 0L

    /** Glissement applique a l'affichage (ms, negatif = image avancee). */
    val presentationSlipMs: Long get() = slipMs.get()

    /** Consigne demandee : le banc peut ainsi distinguer ce qui est voulu de ce qui est fait. */
    val requestedSlipMs: Long get() = slipCibleMs.get()

    /**
     * Vrai quand l'image ne peut plus etre retardee davantage : la consigne a touche son plafond.
     * C'est le signal que les filets de rattrapage brutal (vider l'AudioTrack, donc couper le son)
     * peuvent jouer : tant que l'image a du jeu, c'est elle qui doit suivre, pas le son.
     */
    val slipSature: Boolean get() = slipCibleMs.get() >= SLIP_RETARD_MAX_MS - 50L

    /**
     * Vrai quand l'image ne peut plus avancer davantage : la consigne a touche le plancher de
     * glissement, borne calculee a la derniere demande (la marge de la file video). Sans cette
     * copie fidele de ce que requestSlip accepterait, un son en avance paralyse l'asservissement
     * sans que personne ne le voie : chaque correction etait refusee, labial reste +633 ms.
     */
    val slipPlancher: Boolean get() = slipCibleMs.get() <= -(lastAvanceMs - 50L)

    /**
     * Ecart labial vise par l'utilisateur (ms) : la cible de l'asservissement, deplacee par les
     * reglages a l'oreille (Page + / Page -). 0 = alignement sur l'image.
     *
     * Le reglage a l'oreille compense une latence que le banc ne mesure pas (la sortie audio de
     * la TV elle-meme, un amplificateur ou une barre de son). Sans cible, l'asservissement
     * ramenerait labial vers 0 detruirait ce reglage en quelques secondes : vu sur TF1 le 06/11
     * a 23:03, ou 4 touches Page - puis 4 touches Page + ont declenche 7 corrections
     * automatiques (n13 a n19) qui annulaient ce que l'oeil venait de regler.
     */
    @Volatile var labialTargetMs: Long = 0L
        private set

    /** Horodatage (uptimeMillis) de la derniere mesure de phase. */
    @Volatile var phaseAtMs: Long = 0L
        private set

    /** Images que la pompe video a jugees trop vieilles pour l'affichage : le sautillement. */
    @Volatile var droppedVideoFrames: Long = 0L
        private set

    /** Vrai quand la pompe audio doit suivre l'horloge commune. */
    val sharedAudio: Boolean get() = mode == MODE_MEDIA

    /** Decalage applique a la sortie audio (compensation de latence). */
    val audioOffset: Long get() = audioOffsetMs

    /** Reglage a la telecommande : sert a l'amorce du prochain direct. */
    fun setAudioOffset(value: Long) {
        if (value == audioOffsetMs) {
            return
        }
        audioOffsetMs = value
        Log.i(TAG, "horloge: decalage audio regle a $value ms")
    }

    /**
     * Decalage reclame pendant le direct (telecommande), consomme par la pompe audio :
     * positif = retarder le son (silence insere), negatif = l'avancer (echantillons passes).
     * C'est le reglage a l'oreille, sans interrompre la lecture.
     */
    private val pendingShiftMs = java.util.concurrent.atomic.AtomicLong(0L)

    /** Total deja applique au contenu audio depuis le debut du direct. */
    @Volatile var appliedShiftMs: Long = 0L
        private set

    /**
     * Temps de flux reellement pose sur la sortie audio depuis l'amorce (ms), silences exclus :
     * ce que la TV a vraiment joue. La tete de lecture, elle, avance meme quand la pompe n'a
     * rien a offrir — la phase habituelle (`audioPhaseMs`) ne voit donc ni un sous-remplissage
     * prolonge, ni un fragment laisse de cote par le producteur. Mesure France 3 Bretagne du
     * 07/11 : labial annonce -14 ms alors que l'ecran voyait un decalage de plusieurs secondes.
     */
    @Volatile var audioContentMs: Long = UNMEASURED
        private set

    /**
     * Trou de sortie (ms) : la tete de lecture qui a tourne sans matiere. Positif = le son est
     * derriere l'image d'autant, meme si la phase mesuree reste a zero.
     */
    @Volatile var audioGapMs: Long = 0L
        private set

    /** Contenu audio que le producteur lui-mete laisse de cote (file pleine, creneaux sautes). */
    private val producerGapMs = java.util.concurrent.atomic.AtomicLong(0L)

    /** A snapshotter par la pompe audio : seule la variation depuis sa derniere mesure compte. */
    val producerGapTotalMs: Long get() = producerGapMs.get()

    /**
     * Le producteur audio a jete du contenu : la pompe ne le verra jamais passer. Sans cette
     * trace, le temps de flux qu'elle joue paraitrait plus vieux qu'il n'est et le decalage
     * son/image obtenu a l'oreille ne correspondrait a aucune mesure.
     */
    fun noteProducerGap(label: String, gapMs: Long, reason: String) {
        if (label != "audio" || gapMs <= 0L) {
            return
        }
        val total = producerGapMs.addAndGet(gapMs)
        Log.w(TAG, "horloge: le producteur audio a laisse $gapMs ms de cote ($reason, total $total ms)")
    }

    /**
     * Contenu audio jeté par la pompe (échantillons jugés trop vieux) depuis le début du direct.
     * Un trou de contenu ne se voit dans aucune phase : la mesure repart de zéro après le trou
     * (bases recalibrées), si bien qu'un saut de 3 s du côté du son laisse labial à 0 ms alors
     * que l'écran voit 3 s de décalage. Mesure TF1 du 05/12 (pid 15706) : deux trous de 3 157 ms
     * en 5 min, labial annoncé +2 ms, utilisateur « le son a 8 secondes d'avance ». Ce total est
     * la seule grandeur qui rend un tel saut visible au banc.
     */
    private val contentDroppedMs = java.util.concurrent.atomic.AtomicLong(0L)
    val contentDroppedTotalMs: Long get() = contentDroppedMs.get()

    /** La pompe audio a passé du contenu sans le jouer : consigné, jamais rattrapé ici. */
    fun noteContentDropped(deltaMs: Long, reason: String) {
        if (deltaMs <= 0L) {
            return
        }
        val total = contentDroppedMs.addAndGet(deltaMs)
        // Alerte a chaque palier de 250 ms : un trou de son survenu a la 90e minute doit se voir
        // autant que le premier de la seance (le banc dure des heures).
        if (total / ALARM_CONTENU_MS > (total - deltaMs) / ALARM_CONTENU_MS) {
            Log.w(TAG, "horloge: $total ms de son passes sans etre joues depuis l'amorce " +
                "($reason) : le son a saute, la phase ne le verra pas")
        }
    }

    /** Piste audio videe par un filet de rattrapage : chaque videage est une coupure de son. */
    private val trackPurges = java.util.concurrent.atomic.AtomicLong(0L)
    val trackPurgeCount: Long get() = trackPurges.get()

    /** La pompe vient de vider sa piste : le son est coupe, le banc doit le voir. */
    fun noteTrackPurged(reason: String) {
        val total = trackPurges.incrementAndGet()
        Log.w(TAG, "horloge: piste audio videe $total fois depuis l'amorce ($reason)")
    }

    fun requestAudioShift(deltaMs: Long) {
        if (deltaMs == 0L) {
            return
        }
        pendingShiftMs.addAndGet(deltaMs)
        Log.i(TAG, "horloge: decalage audio demande $deltaMs ms " +
            "(en attente ${pendingShiftMs.get()} ms)")
    }

    /**
     * Abandonne le decalage audio reclame et pas encore applique : une remise a l'heure brutale
     * (AudioTrack vide) rend ce qui reste en attente obsolete, et le conserver creuserait le
     * retard qu'on vient de corriger.
     */
    fun discardPendingShift(reason: String) {
        val pending = pendingShiftMs.getAndSet(0L)
        if (pending != 0L) {
            Log.i(TAG, "horloge: $pending ms de decalage audio abandonnes ($reason)")
        }
    }

    /**
     * Deplace la cible labiale d'un reglage fait a l'oreille. Sens mesure (07/11 a 00:15,
     * pid 30572) : un decalage positif insere du silence et fait DESCENDRE labial de 73 ms
     * (son -9 -> -80) ; un decalage negatif passe des echantillons et le fait MONTER. La visee
     * suit donc l'inverse du decalage applique : Page - (son avance) remonte la visee.
     */
    fun noteManualShift(deltaMs: Long) {
        if (deltaMs == 0L) {
            return
        }
        labialTargetMs -= deltaMs
        Log.i(TAG, "horloge: cible labiale reglee a $labialTargetMs ms (reglage manuel $deltaMs ms)")
    }

    /** Ecart restant entre la mesure et la visee : positif = le son est trop en avance. */
    fun labialError(): Long {
        val labial = labialMs
        if (labial == UNMEASURED) {
            return 0L
        }
        return labial - labialTargetMs
    }

    /** Consomme jusqu'a `budgetMs` de decalage : le reste est reporte a l'ecriture suivante. */
    fun takeAudioShift(budgetMs: Long): Long {
        while (true) {
            val pending = pendingShiftMs.get()
            if (pending == 0L) {
                return 0L
            }
            val taken = if (pending > 0) minOf(pending, budgetMs) else maxOf(pending, -budgetMs)
            if (pendingShiftMs.compareAndSet(pending, pending - taken)) {
                appliedShiftMs += taken
                return taken
            }
        }
    }

    /** mediaUs : temps du flux en microsecondes (unites de piste x 1 000 000 / timescale). */
    fun anchor(mediaUs: Long) {
        if (mediaBaseUs < 0) {
            mediaBaseUs = mediaUs
            wallBaseMs = SystemClock.uptimeMillis()
            Log.i(TAG, "horloge: ancre posee sur le flux a " + mediaUs / 1_000 +
                " ms (mode $mode, decalage audio $audioOffsetMs ms)")
        }
    }

    /** Vrai quand une ancre existe : tout ce qui se cale sur l'heure du direct l'attend. */
    val anchored: Boolean get() = mediaBaseUs >= 0L

    /** Vrai quand une ancre existe deja (l'autre pompe peut alors se caler dessus). */
    fun awaitAnchor(timeoutMs: Long): Boolean {
        val limit = SystemClock.uptimeMillis() + timeoutMs
        while (mediaBaseUs < 0 && SystemClock.uptimeMillis() < limit) {
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return mediaBaseUs >= 0
    }

    /**
     * Instant mural (echelle uptimeMillis) ou le contenu de ce temps de flux doit sortir.
     * `extraMs` decale la sortie : utile pour corriger la latence propre a l'AudioTrack.
     */
    fun wallFor(mediaUs: Long, extraMs: Long = 0): Long {
        val base = mediaBaseUs
        if (base < 0) {
            return SystemClock.uptimeMillis()
        }
        return wallBaseMs + (mediaUs - base) / 1_000 + extraMs
    }

    /** Temps du flux (microsecondes) correspondant a l'instant mural courant. */
    fun mediaUsNow(): Long {
        val base = mediaBaseUs
        if (base < 0) {
            return -1L
        }
        return base + (SystemClock.uptimeMillis() - wallBaseMs) * 1_000
    }

    /**
     * Recaler l'ancre a l'instant ou les pompes demarrent : le contenu qui va vraiment etre
     * affiche devient « l'heure du direct ». L'ancre est posee bien avant (il faut charger la
     * licence, les segments d'init et l'amorce audio, soit 1 a 2 s) : sans ce recalage la pompe
     * video jette une rafale d'images et la pompe audio une rafale de son uniquement pour
     * rattraper ce temps passe, et le son demarre plusieurs secondes apres l'image.
     */
    fun rebase(mediaUs: Long) {
        val elapsed = if (mediaBaseUs >= 0) SystemClock.uptimeMillis() - wallBaseMs else 0L
        mediaBaseUs = mediaUs
        wallBaseMs = SystemClock.uptimeMillis()
        Log.i(TAG, "horloge: ancre recalee de $elapsed ms sur le contenu qui demarre")
    }

    /** Ecart (ms) entre l'instant vise et l'instant reel : positif = en retard. */
    fun lateness(mediaUs: Long, extraMs: Long = 0): Long =
        SystemClock.uptimeMillis() - wallFor(mediaUs, extraMs)

    /** Temps de flux en microsecondes pour un echantillon de la piste. */
    fun mediaUsOf(units: Long, timescale: Long): Long {
        val scale = if (timescale > 0) timescale else 90_000L
        // Les timelines Free partent d'un horodatage d'epoch (1,6e14 en 90 000 e/s) : multiplier
        // d'abord par 1 000 000 fait deborder le Long et rend l'ancre comme les phases absurdes.
        val whole = units / scale
        val rest = units % scale
        return whole * 1_000_000L + rest * 1_000_000L / scale
    }

    /**
     * Marge de la file video (ms) : contenu deja telecharge que l'image peut se permettre de
     * jouer plus tard. Publiee par la pompe video a chaque bilan ; c'est le pret maximal du
     * glissement accepte, au-dela l'image n'aurait plus rien a afficher.
     */
    @Volatile private var videoMarginStoreMs: Long = 0L

    /** Marge actuelle de la file video, en millisecondes de contenu. */
    val videoMarginMs: Long get() = videoMarginStoreMs

    /** La pompe video dit combien de creneaux elle a d'avance, et leur duree. */
    fun noteVideoFeed(slots: Int, slotMs: Long) {
        videoMarginStoreMs = (slots - 1).coerceAtLeast(0) * slotMs
    }

    /**
     * Demande un deplacement de l'image (ms, signe : positif = retarder l'image, negatif =
     * l'avancer). `margeMs` est le contenu deja telecharge que la file video peut preter : avancer
     * l'image la consomme, on n'avance donc que de ce qui est reellement la, en gardant du jeu
     * sous le pied. Retarder l'image la remplit : seul le plafond general la borne.
     *
     * La consigne est ramenee aux bornes, puis appliquee par `stepSlip` — jamais d'un coup.
     */
    /** Avance consentie a la derniere demande de glissement (see slipPlancher). */
    @Volatile private var lastAvanceMs: Long = SLIP_AVANCE_MAX_MS

    fun requestSlip(deltaMs: Long, margeMs: Long, reason: String): Long {
        if (deltaMs == 0L) {
            return slipCibleMs.get()
        }
        val avance = minOf(SLIP_AVANCE_MAX_MS, maxOf(0L, margeMs - SLIP_MARGE_PLANCHER_MS))
        val retard = SLIP_RETARD_MAX_MS
        lastAvanceMs = avance
        var current = slipCibleMs.get()
        var wanted = (current + deltaMs).coerceIn(-avance, retard)
        while (!slipCibleMs.compareAndSet(current, wanted)) {
            current = slipCibleMs.get()
            wanted = (current + deltaMs).coerceIn(-avance, retard)
        }
        val consigne = wanted
        val obtenu = wanted - current
        if (obtenu != 0L) {
            Log.i(TAG, "horloge: image decalee de $obtenu ms (demande $deltaMs ms, consigne " +
                "$consigne ms, applique $slipMs ms, file $margeMs ms, $reason)")
        } else {
            Log.w(TAG, "horloge: decalage image de $deltaMs ms refuse (consigne $consigne ms, " +
                "file $margeMs ms, $reason)")
        }
        return consigne
    }

    /**
     * Rapproche `slipMs` de la consigne a petit debit (SLIP_RAMPE_MS_PAR_S d'image decalee par
     * seconde murale). Appelee par la pompe image, image par image : c'est la que l'heure
     * d'affichage est decidee, donc c'est la que le pas doit etre fait.
     */
    fun stepSlip(nowMs: Long = SystemClock.uptimeMillis()) {
        val cible = slipCibleMs.get()
        val current = slipMs.get()
        if (cible == current) {
            return
        }
        val since = if (slipPasAtMs == 0L) 0L else nowMs - slipPasAtMs
        slipPasAtMs = nowMs
        val pas = SLIP_RAMPE_MS_PAR_S * since / 1_000L
        if (pas <= 0L) {
            return
        }
        slipMs.set(
            if (cible > current) minOf(cible, current + pas) else maxOf(cible, current - pas)
        )
    }

    /** Une piste videe repart a l'heure du direct : la latence consentie ne doit pas survivre. */
    fun resetSlip(reason: String) {
        val previous = slipMs.getAndSet(0L)
        slipCibleMs.set(0L)
        slipPasAtMs = 0L
        if (previous != 0L) {
            Log.i(TAG, "horloge: glissement de $previous ms oublie ($reason)")
        }
    }

    /** Mesure audio (NativeAudio) : joue par rapport a l'heure du direct. */
    fun noteAudioPhase(driftMs: Long) {
        audioPhaseMs = driftMs
        phaseAtMs = SystemClock.uptimeMillis()
        recomputeLabial()
    }

    /**
     * Mesure audio absolue (NativeAudio) : temps de flux vraiment joue depuis l'amorce, et part
     * de tete de lecture restee sans matiere. Deux mesures complementaires : la phase compare la
     * sortie au temps mural, le contenu compare le flux joue au temps mural.
     */
    fun noteAudioContent(contentMs: Long, gapMs: Long) {
        audioContentMs = contentMs
        audioGapMs = gapMs
    }

    /** Mesure video (NativeDashFlow) : image affichee par rapport a l'heure du direct. */
    fun noteVideoPhase(driftMs: Long, droppedTotal: Long = -1L) {
        videoPhaseMs = driftMs
        if (droppedTotal >= 0L) {
            droppedVideoFrames = droppedTotal
        }
        phaseAtMs = SystemClock.uptimeMillis()
        recomputeLabial()
    }

    private fun recomputeLabial() {
        if (audioPhaseMs == UNMEASURED) {
            return
        }
        val video = if (videoPhaseMs == UNMEASURED) 0L else videoPhaseMs
        labialMs = audioPhaseMs + video
    }

    /** Ligne de mesure du banc (HUD et logcat) : aucune donnee sensible. */
    fun describe(): String {
        val audio = if (audioPhaseMs == UNMEASURED) "?" else "$audioPhaseMs"
        val video = if (videoPhaseMs == UNMEASURED) "?" else "$videoPhaseMs"
        val labial = if (labialMs == UNMEASURED) "?" else "$labialMs"
        val shift = pendingShiftMs.get()
        val cible = labialTargetMs
        val gap = audioGapMs
        val slip = slipMs.get()
        val consigne = slipCibleMs.get()
        val saute = contentDroppedMs.get()
        val videes = trackPurges.get()
        return "mode=$mode son=$audio ms image=$video ms labial=$labial ms cible=$cible ms " +
            (if (saute > 0L) "son-saute=$saute ms " else "") +
            (if (videes > 0L) "pistes-videes=$videes " else "") +
            (if (slip != 0L || consigne != 0L)
                "glissement=$slip ms (consigne $consigne ms) " else "") +
            "reglage=$audioOffsetMs ms decalage applique=$appliedShiftMs ms " +
            "images jetees=$droppedVideoFrames " +
            (if (shift != 0L) "en attente=$shift ms " else "en attente=0 ms ") +
            (if (gap > 0L) "son manque=$gap ms" else "son complet")
    }
}
