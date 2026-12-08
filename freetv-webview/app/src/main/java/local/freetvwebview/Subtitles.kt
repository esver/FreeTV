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

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sous-titres des pistes DASH `stpp` (TTML fragmente en fMP4) de Free.
 *
 * Mesure faite hors TV (IA/tools/stpp.py, 41 fragments rels de TF1) :
 *  - les pistes de texte ne portent AUCUNE protection : aucun ContentProtection dans le manifeste,
 *    aucun KID dans les fragments. Leur lecture ne demande donc aucune licence ;
 *  - un fragment = un document TTML complet (94 octets quand il n'y a rien a afficher) ;
 *  - les temps sont des horloges TTML en secondes d'epoch : `begin="498322:52:52.330"` =
 *    1 793 962 372,330 s, la meme echelle que le `tfdt` des pistes video/audio (1 614 566 148 480 000
 *    en 90 000 e/s). Un cue est donc directement comparable a l'heure du flux de MediaClock ;
 *  - TF1 declare deux pistes : 455 « caption » (porte le texte, avec les ambiances) et
 *    461 « subtitle » (mesuree vide sur 45 fragments consecutifs). L'ordre du manifeste ne suffit
 *    pas : d'ou la bascule apres une serie de fragments vides.
 *
 * Rien n'est journalise qui ressemble a un jeton ou une cle.
 */
class SubtitleCue(val startUs: Long, var endUs: Long, val text: String)

class SubtitlePlayer(
    /** Sources des pistes de texte : relancees a chaque tour, le manifeste est recharge en direct. */
    private val candidates: () -> List<Mpd.Representation>,
    private val clock: MediaClock,
    private val keepGoing: AtomicBoolean,
    /** Appellee a chaque changement de ligne : null = plus rien a afficher. */
    private val onLine: (String?) -> Unit,
) {
    companion object {
        private const val TAG = "FreeTvWebView"
        /** Fragments consecutifs sans texte avant de basculer sur l'autre piste declaree. */
        private const val EMPTY_SWITCH_FRAGMENTS = 12
        /** Pas de l'afficheur : assez fin pour ne pas manquer un changement de ligne. */
        private const val TICK_MS = 120L
        /** Un meme dialogue apparait dans deux fragments qui se chevauchent : seuil de rapprochement. */
        private const val DEDUPE_US = 3_000_000L
        /** Les lignes plus vieilles que ca sont oubliees (un direct ne rejoue pas son passe). */
        private const val KEEP_US = 20_000_000L
        /** Le manifeste peut mettre quelques secondes a livrer ses pistes de texte. */
        private const val TRACK_WAIT_MS = 60_000L
        /** Garde-fou : un document TTML de direct ne depasse pas quelques dizaines de kilo-octets. */
        private const val MAX_DOCUMENT_BYTES = 64 * 1024
    }

    private var thread: Thread? = null

    /** Lignes lues depuis le debut de ce direct (journalisees a l'arret). */
    @Volatile var cuesShown: Int = 0
        private set

    /** Piste reellement utilisee, pour le bandeau et la touche rouge. */
    @Volatile var usedTrack: String = ""
        private set

    val running: Boolean get() = thread != null

    fun start() {
        if (thread != null) {
            return
        }
        val worker = Thread { pump() }
        worker.name = "oqee-sous-titres"
        worker.isDaemon = true
        // Publier le fil AVANT de le lancer : pump() s'arrete des qu'il n'est plus publie.
        thread = worker
        worker.start()
    }

    fun stop() {
        val worker = thread
        thread = null
        onLine(null)
        worker?.interrupt()
    }

    private fun pump() {
        if (!clock.awaitAnchor(TRACK_WAIT_MS)) {
            Log.w(TAG, "sous-titres: pas d'ancre d'horloge, abandon")
            return
        }
        var tracks = candidates()
        var waited = 0L
        while (tracks.isEmpty() && keepGoing.get() && waited < TRACK_WAIT_MS) {
            Thread.sleep(200)
            waited += 200
            tracks = candidates()
        }
        if (tracks.isEmpty()) {
            Log.i(TAG, "sous-titres: aucune piste declaree par le manifeste")
            return
        }
        // Le role declare par le manifeste passe avant son ordre d'ecriture (mesure sur le
        // manifeste du 6 novembre : 455 role « caption » porte le texte, 461 role « subtitle »
        // est vide sur 3 fragments consecutifs relu a 14:55). Sur une autre chaine l'ordre du
        // manifeste pourrait etre l'inverse : la bascule apres fragments vides reste la reserve.
        tracks = tracks.sortedBy { if (it.role.equals("caption", true)) 0 else 1 }
        var active = 0
        var emptyStreak = 0
        var nextFetch = -1L
        val cues = ArrayList<SubtitleCue>()
        var shown: String? = null
        usedTrack = tracks[0].describe()
        Log.i(TAG, "sous-titres: ${tracks.size} piste(s) declaree(s), lecture de ${tracks[0].id} " +
            "(aucune protection, aucune licence)")

        while (keepGoing.get()) {
            val rep = tracks[active.coerceIn(0, tracks.size - 1)]
            val scale = if (rep.timescale > 0) rep.timescale else 90_000L
            val step = if (rep.segmentDuration > 0) rep.segmentDuration else 288_000L
            val nowUs = clock.mediaUsNow()
            if (nowUs < 0) {
                Thread.sleep(TICK_MS)
                continue
            }
            val nowUnits = nowUs / 1_000_000L * scale
            if (nextFetch < 0) {
                // On entre dans le direct par le creneau en cours, pas par le debut de la timeline.
                nextFetch = rep.segmentTimes.lastOrNull { it <= nowUnits } ?: nowUnits
            }
            if (nextFetch <= nowUnits) {
                val time = rep.segmentTimes.lastOrNull { it <= nextFetch } ?: nextFetch
                val response = NativeHttp.get(rep.segmentUrl(time))
                if (response == null || response.status !in 200..299) {
                    Log.w(TAG, "sous-titres: fragment $time indisponible " +
                        "(${response?.status ?: "aucune reponse"}) : on reprend a l'heure du direct")
                    nextFetch = nowUnits + 1
                } else {
                    val fresh = readCues(response.body, scale)
                    if (fresh.isEmpty()) {
                        emptyStreak++
                        if (emptyStreak >= EMPTY_SWITCH_FRAGMENTS && tracks.size > 1) {
                            active = (active + 1) % tracks.size
                            emptyStreak = 0
                            usedTrack = tracks[active].describe()
                            Log.i(TAG, "sous-titres: ${rep.id} sans texte depuis $EMPTY_SWITCH_FRAGMENTS " +
                                "fragments, bascule sur ${tracks[active].id}")
                        }
                    } else {
                        emptyStreak = 0
                        cuesShown += fresh.size
                        merge(cues, fresh)
                    }
                    nextFetch = time + step
                }
            }

            // Calee sur l'ECRAN, pas sur l'heure du flux : l'affichage a sa propre avance
            // (mesuree ~35 ms sur cette TV), c'est elle que l'oeil compare a la voix.
            val videoPhase = if (clock.videoPhaseMs == Long.MIN_VALUE) 0L else clock.videoPhaseMs
            val shownAt = clock.mediaUsNow() - videoPhase * 1_000L
            val current = cues.lastOrNull { it.startUs <= shownAt && shownAt < it.endUs }?.text
            if (current != shown) {
                shown = current
                onLine(current)
            }
            cues.removeAll { it.endUs < shownAt - KEEP_US }
            try {
                Thread.sleep(TICK_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
        Log.i(TAG, "sous-titres: ${cuesShown} lignes lues sur $usedTrack")
    }

    /** Deux fragments qui se chevauchent reprennent souvent la meme ligne : une seule a l'ecran. */
    private fun merge(into: ArrayList<SubtitleCue>, fresh: List<SubtitleCue>) {
        for (cue in fresh) {
            val twin = into.firstOrNull {
                it.text == cue.text && it.startUs < cue.endUs && cue.startUs < it.endUs &&
                    kotlin.math.abs(it.startUs - cue.startUs) < DEDUPE_US
            }
            if (twin != null) {
                if (cue.endUs > twin.endUs) {
                    twin.endUs = cue.endUs
                }
            } else {
                into.add(SubtitleCue(cue.startUs, cue.endUs, cue.text))
            }
        }
        into.sortBy { it.startUs }
        if (into.size > 40) {
            repeat(into.size - 40) { into.removeAt(0) }
        }
    }

    // ------------------------------------------------------------ fragments mp4 -> XML

    private class Box(val type: String, val start: Int, val body: Int, val end: Int)

    private fun topLevel(data: ByteArray): List<Box> {
        val out = ArrayList<Box>()
        var p = 0
        while (p + 8 <= data.size) {
            var size = u32(data, p)
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            if (type.any { it < ' ' || it > '~' }) {
                break
            }
            var body = p + 8
            if (size == 1L) {
                if (p + 16 > data.size) {
                    break
                }
                size = u64(data, p + 8)
                body = p + 16
            } else if (size == 0L) {
                size = (data.size - p).toLong()
            }
            if (size < 8 || p + size > data.size) {
                break
            }
            out.add(Box(type, p, body, (p + size).toInt()))
            p += size.toInt()
        }
        return out
    }

    private fun children(data: ByteArray, box: Box): List<Box> {
        val out = ArrayList<Box>()
        var p = box.body
        while (p + 8 <= box.end) {
            var size = u32(data, p)
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            if (type.any { it < ' ' || it > '~' }) {
                break
            }
            var body = p + 8
            if (size == 1L) {
                if (p + 16 > box.end) {
                    break
                }
                size = u64(data, p + 8)
                body = p + 16
            } else if (size == 0L) {
                size = (box.end - p).toLong()
            }
            if (size < 8 || p + size > box.end) {
                break
            }
            out.add(Box(type, p, body, (p + size).toInt()))
            p += size.toInt()
        }
        return out
    }

    private fun u8(data: ByteArray, at: Int): Int = data[at].toInt() and 0xFF

    private fun u32(data: ByteArray, at: Int): Long =
        (u8(data, at).toLong() shl 24) or (u8(data, at + 1).toLong() shl 16) or
            (u8(data, at + 2).toLong() shl 8) or u8(data, at + 3).toLong()

    private fun u64(data: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or u8(data, at + i).toLong()
        }
        return value
    }

    /** Un fragment stpp : moof (tfhd+tfdt+trun) puis mdat, dont chaque echantillon est un TTML. */
    private fun readCues(segment: ByteArray, scale: Long): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val boxes = topLevel(segment)
        for ((index, moof) in boxes.withIndex()) {
            if (moof.type != "moof") {
                continue
            }
            var defaultSize = 0
            var dataOffset = -1L
            val sizes = ArrayList<Int>()
            for (box in children(segment, moof)) {
                when (box.type) {
                    "tfhd" -> {
                        val flags = (u32(segment, box.body).toInt() and 0xFFFFFF)
                        var cursor = box.body + 8
                        if (flags and 0x000001 != 0) cursor += 8
                        if (flags and 0x000002 != 0) cursor += 4
                        if (flags and 0x000004 != 0) cursor += 4
                        if (flags and 0x000008 != 0 && cursor + 4 <= box.end) {
                            defaultSize = u32(segment, cursor).toInt()
                            cursor += 4
                        }
                    }
                    "trun" -> {
                        val flags = (u32(segment, box.body).toInt() and 0xFFFFFF)
                        val count = u32(segment, box.body + 4).toInt()
                        var cursor = box.body + 8
                        if (flags and 0x000001 != 0 && cursor + 4 <= box.end) {
                            dataOffset = u32(segment, cursor).toInt().toLong()
                            cursor += 4
                        }
                        if (flags and 0x000004 != 0) cursor += 4
                        repeat(count) {
                            var size = defaultSize
                            if (flags and 0x000100 != 0) cursor += 4
                            if (flags and 0x000200 != 0 && cursor + 4 <= box.end) {
                                size = u32(segment, cursor).toInt()
                                cursor += 4
                            }
                            if (flags and 0x000400 != 0) cursor += 4
                            if (flags and 0x000800 != 0) cursor += 4
                            if (flags and 0x001000 != 0) cursor += 4
                            sizes.add(size)
                        }
                    }
                }
            }
            val mdat = boxes.drop(index + 1).takeWhile { it.type != "moof" }
                .firstOrNull { it.type == "mdat" } ?: continue
            // Mesure sur les fragments de Free : trun n'annonce que data_offset, et le mdat
            // contient un seul document TTML. Quand les tailles ne sont pas annoncees fragment
            // par fragment, on prend donc le mdat entier (le lire au kilometre aurait noye le XML).
            val declared = sizes.filter { it > 0 }
            val lengths = if (declared.isNotEmpty()) declared
                else listOf((mdat.end - mdat.body).coerceAtMost(MAX_DOCUMENT_BYTES))
            var position = if (dataOffset >= 0) moof.start + dataOffset.toInt() else mdat.body
            for (size in lengths) {
                if (size <= 0 || position < mdat.body || position + size > mdat.end) {
                    break
                }
                out.addAll(parseTtml(String(segment, position, size, Charsets.UTF_8), scale))
                position += size
            }
        }
        return out
    }

    // ------------------------------------------------------------ TTML -> lignes

    private val paragraph = Regex("""<p\b([^>]*)>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val attribute = Regex("""\b(begin|end|t|d)="([^"]*)"""")

    /**
     * `begin`/`end` en horloge TTML (secondes d'epoch pour Free) ou `t`/`d` en unites de piste.
     * Les balises interieures (`<br/>`, `<span tts:color=...>`) deviennent du texte et des lignes.
     */
    private fun parseTtml(xml: String, scale: Long): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        for (match in paragraph.findAll(xml)) {
            val attrs = match.groupValues[1]
            val body = match.groupValues[2]
            val values = attribute.findAll(attrs).associate { it.groupValues[1] to it.groupValues[2] }
            val text = plainText(body)
            if (text.isEmpty()) {
                continue
            }
            var startUs = clockToMicros(values["begin"])
            var endUs = clockToMicros(values["end"])
            val units = values["t"]?.toLongOrNull()
            if (startUs == null && units != null) {
                startUs = units * 1_000_000L / scale
                endUs = values["d"]?.toLongOrNull()?.let { startUs + it * 1_000_000L / scale }
            }
            val from = startUs ?: continue
            val to = endUs?.takeIf { it > from } ?: (from + 3_000_000L)
            out.add(SubtitleCue(from, to, text))
        }
        return out
    }

    /** "498322:52:52.330" -> 1 793 962 372 330 000 microsecondes ; "1250ms" -> 1 250 000. */
    private fun clockToMicros(value: String?): Long? {
        val text = value?.trim() ?: return null
        val offset = Regex("""^(\d+(?:\.\d+)?)(ms|s|m|h)$""").matchEntire(text)
        if (offset != null) {
            val number = offset.groupValues[1].toDouble()
            val factor = when (offset.groupValues[2]) {
                "ms" -> 1_000L
                "s" -> 1_000_000L
                "m" -> 60_000_000L
                else -> 3_600_000_000L
            }
            return (number * factor).toLong()
        }
        val clock = Regex("""^(?:(\d+):)?(?:(\d+):)?(\d+)(?:\.(\d+))?$""").matchEntire(text)
            ?: return null
        val hours = clock.groupValues[1].toLongOrNull() ?: 0L
        val minutes = clock.groupValues[2].toLongOrNull() ?: 0L
        val seconds = clock.groupValues[3].toLongOrNull() ?: 0L
        val fraction = clock.groupValues[4]
        val micros = (hours * 3_600L + minutes * 60L + seconds) * 1_000_000L +
            (fraction.padEnd(6, '0').take(6).toLongOrNull() ?: 0L)
        return micros
    }

    private fun plainText(body: String): String {
        val broken = body.replace(Regex("""<br\s*/?>"""), "\n")
        val stripped = broken.replace(Regex("""<[^>]*>"""), "")
            .replace("&apos;", "'").replace("&#39;", "'")
            .replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        return stripped.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    }
}
