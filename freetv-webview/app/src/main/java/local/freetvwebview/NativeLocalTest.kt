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
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Banc d'essai de controle : decode un fragment MP4 H.264 NON chiffre lu dans /data/local/tmp,
 * sans MediaDrm ni MediaCrypto.
 *
 * But : separer les causes possibles du « 0 image rendue » observe sur les segments chiffres
 * de Free (log tv-csd-avcclean) alors que les echantillons sont verifieds (le fichier
 * oqee_clear.mp4, reextrait par un script, donne bien 150 images dans un flux Annex-B).
 *
 * Quatre styles de lecture, pour discriminer les coupables :
 *  - "pump"      : notre pompe manuelle (dequeueInputBuffer / dequeueOutputBuffer) ;
 *  - "extractor" : MediaExtractor + MediaCodec, la voie canonique d'un lecteur ;
 *  - "async"     : MediaCodec en mode rappel (le client ne pompe plus les tampons) ;
 *  - "player"    : MediaPlayer du systeme, temoin de reference (il lit ce fichier sans souci).
 *
 * Le fichier est pousse par adb : adb push oqee_clear.mp4 /data/local/tmp/oqee/oqee_clear.mp4
 * Lance par : am start -n local.freetvwebview/.NativePlayerActivity --es file <chemin> [--es style extractor]
 */
object NativeLocalTest {

    private const val TAG = "FreeTvWebView"

    /** Taille maximale d'un echantillon observee dans les fragments Free. */
    private const val MAX_RUN_MS = 30_000L

    fun run(
        surface: Surface,
        file: String,
        codecName: String,
        csdMode: String,
        useSurface: Boolean,
        sendEndOfStream: Boolean,
        annexBSamples: Boolean,
        style: String,
        formatSource: String,
        sampleSource: String,
        status: (String) -> Unit,
    ): Int {
        Log.i(TAG, "test: ===== lecture locale $file style=$style decodeur=$codecName " +
            "csd=$csdMode surface=$useSurface eos=$sendEndOfStream annexb=$annexBSamples =====")
        // Les styles « player » et « extractor » n'utilisent pas notre lecture de boites :
        // ils partent du fichier tel quel, ce qui isole completement notre parseur MP4.
        if (style == "player") {
            return runPlayer(surface, file, useSurface, status)
        }
        if (style == "extractor") {
            return runExtractor(file, codecName, surface, useSurface, status)
        }
        val bytes = try {
            File(file).readBytes()
        } catch (t: Throwable) {
            Log.w(TAG, "test: fichier illisible : ${t::class.java.simpleName} ${t.message}")
            status("Echec : fichier illisible (${t::class.java.simpleName})")
            return 0
        }
        Log.i(TAG, "test: ${bytes.size} octets lus")

        val init = Fmp4.parseInit(bytes)
        val track = init.tracks.firstOrNull { it.isVideo }
        if (track == null) {
            Log.w(TAG, "test: aucune piste video dans le fichier")
            status("Echec : pas de piste video")
            return 0
        }
        // Fichier clair : aucun senc, donc motif « entierement clair ».
        val raw = Fmp4.readSamples(listOf(bytes), "00000000-0000-0000-0000-000000000000", 0, track.timescale)
        val samples = raw.map {
            Fmp4.Sample(
                data = if (annexBSamples) NativeDashFlow.annexBOf(it.data) ?: it.data else it.data,
                iv = ByteArray(16),
                kidHex = null,
                clearBytes = it.data.size,
                encryptedBytes = 0,
                units = it.units,
                timescale = it.timescale,
                flags = it.flags,
            )
        }
        if (samples.isEmpty()) {
            status("Echec : aucun echantillon")
            return 0
        }
        Log.i(TAG, "test: ${samples.size} echantillons clairs, taille moyenne " +
            "${samples.sumOf { it.data.size } / samples.size} o, max ${samples.maxOf { it.data.size }} o")
        Log.i(TAG, "test: echantillon 0 = ${NativeLicense.toHex(samples[0].data.copyOf(16))} " +
            "(annexb=$annexBSamples)")

        return when (style) {
            "async" -> runPump(codecName, track, samples, surface, useSurface, csdMode,
                sendEndOfStream, async = true, status = status)
            "hybride" -> runHybride(file, codecName, track, samples, surface, useSurface, csdMode,
                formatSource, sampleSource, status)
            else -> runPump(codecName, track, samples, surface, useSurface, csdMode,
                sendEndOfStream, async = false, status = status)
        }
    }

    // ----------------------------------------------------------------- pompe manuelle

    private fun runPump(
        codecName: String,
        track: Fmp4.Track,
        samples: List<Fmp4.Sample>,
        surface: Surface,
        useSurface: Boolean,
        csdMode: String,
        sendEndOfStream: Boolean,
        async: Boolean,
        status: (String) -> Unit,
    ): Int {
        var codec: MediaCodec? = null
        val fed = AtomicInteger(0)
        val rendered = AtomicInteger(0)
        var loggedCapacity = false
        try {
            codec = if (codecName == "auto") {
                MediaCodec.createDecoderByType("video/avc")
            } else {
                MediaCodec.createByCodecName(codecName)
            }
            val format = MediaFormat.createVideoFormat("video/avc", track.width, track.height)
            val label = NativeDashFlow.applyCsd(format, track, csdMode)
            if (async) {
                codec.setCallback(asyncCallback(fed, rendered, samples.size, samples, useSurface))
            }
            codec.configure(format, if (useSurface) surface else null, null, 0)
            if (async) {
                codec.start()
                Log.i(TAG, "test: $codecName configure asynchrone ($label), sans session DRM")
                return drainAsync(codec, fed, rendered, samples.size, status)
            }
            codec.start()
            Log.i(TAG, "test: $codecName configure synchrone ($label), sans session DRM")
            Log.i(TAG, "test: format d'entree ${codec.inputFormat}")
            Log.i(TAG, "test: format de sortie juste apres start ${codec.outputFormat}")

            val info = MediaCodec.BufferInfo()
            val unitsBase = samples.first().units
            var lastPts = -1L
            var next = 0
            var idleOut = 0
            var idleIn = 0
            var eosSent = false
            var eosSeen = false
            var inputStarved = 0
            val wallBase = SystemClock.uptimeMillis()

            while (true) {
                // 1) nourrir l'entree tant qu'il reste des echantillons
                if (next < samples.size) {
                    val inputIndex = codec.dequeueInputBuffer(20_000)
                    if (inputIndex >= 0) {
                        val buffer = codec.getInputBuffer(inputIndex)
                        if (buffer == null) {
                            Log.w(TAG, "test: tampon d'entree nul a l'index $inputIndex : arret")
                            break
                        }
                        if (!loggedCapacity) {
                            loggedCapacity = true
                            Log.i(TAG, "test: capacite du tampon d'entree ${buffer.capacity()} o " +
                                "(echantillon le plus gros ${samples.maxOf { it.data.size }} o)")
                        }
                        val sample = samples[next]
                        buffer.clear()
                        buffer.put(sample.data)
                        val pts = monotonicPts(presentationTimeUs(sample, unitsBase), lastPts)
                        if (next < 3) {
                            Log.i(TAG, "test: pts echantillon $next = $pts us (echelle ${sample.timescale})")
                        }
                        lastPts = pts
                        codec.queueInputBuffer(inputIndex, 0, sample.data.size, pts, 0)
                        fed.incrementAndGet()
                        next++
                        if (next % 50 == 0) {
                            Log.i(TAG, "test: envoyes=$next rendues=${rendered.get()}")
                        }
                    } else {
                        idleIn++
                        inputStarved++
                    }
                }

                // 2) prevenir le decodeur des que tout est envoye : certaines variantes MTK
                //    ne vident leurs tampons de reorder qu'a la fin du flux.
                if (!eosSent && next >= samples.size && sendEndOfStream) {
                    val index = codec.dequeueInputBuffer(20_000)
                    if (index >= 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                        Log.i(TAG, "test: marqueur de fin de flux envoye (attente de la vidange)")
                    }
                }

                // 3) recolter la sortie
                val out = codec.dequeueOutputBuffer(info, 20_000)
                when {
                    out >= 0 -> {
                        idleOut = 0
                        val count = rendered.incrementAndGet()
                        if (count <= 3 || count % 25 == 0) {
                            Log.i(TAG, "test: image ${count - 1} pts=${info.presentationTimeUs} " +
                                "taille=${info.size} drapeaux=0x" + "%08x".format(info.flags))
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            eosSeen = true
                        }
                        codec.releaseOutputBuffer(out, useSurface)
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleOut = 0
                        Log.i(TAG, "test: format de sortie ${codec.outputFormat}")
                    }
                    out == MediaCodec.INFO_TRY_AGAIN_LATER -> idleOut++
                    else -> idleOut++
                }

                if (eosSeen) {
                    Log.i(TAG, "test: fin de flux reconnue cote sortie")
                    break
                }
                // Grace de 5 s apres le dernier echantillon : leave le soin au decodeur
                // de sortir ses images de reorder.
                if (next >= samples.size && idleOut > 250) {
                    Log.i(TAG, "test: plus de sortie apres $idleOut tentatives")
                    break
                }
                if (inputStarved > 60) {
                    Log.w(TAG, "test: entree saturee ($inputStarved reprises refusees)")
                    break
                }
                if (SystemClock.uptimeMillis() - wallBase > MAX_RUN_MS) {
                    Log.w(TAG, "test: fin sur timeout")
                    break
                }
            }
            status("Test clair ${codecName.substringAfterLast('.')} : " +
                "${rendered.get()} images / ${fed.get()} envoyees")
        } catch (t: Throwable) {
            Log.e(TAG, "test: echec ${t::class.java.simpleName} : ${t.message}")
            status("Test clair : echec ${t::class.java.simpleName} : ${t.message}")
        } finally {
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            Log.i(TAG, "test: envoyes=${fed.get()} rendues=${rendered.get()}")
        }
        return rendered.get()
    }

    /** Rappels MediaCodec : le client ne pompe plus, le decodeur rappel la lecture. */
    private fun asyncCallback(
        fed: AtomicInteger,
        rendered: AtomicInteger,
        total: Int,
        samples: List<Fmp4.Sample>,
        useSurface: Boolean,
    ): MediaCodec.Callback {
        val unitsBase = samples.first().units
        return object : MediaCodec.Callback() {
            private var eosSent = false

            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                val buffer = codec.getInputBuffer(index) ?: return
                val position = fed.get()
                buffer.clear()
                if (position < total) {
                    val sample = samples[position]
                    buffer.put(sample.data)
                    codec.queueInputBuffer(index, 0, sample.data.size,
                        presentationTimeUs(sample, unitsBase), 0)
                    fed.incrementAndGet()
                    if ((position + 1) % 50 == 0) {
                        Log.i(TAG, "test: (async) envoyes=${position + 1} rendues=${rendered.get()}")
                    }
                } else if (!eosSent) {
                    eosSent = true
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    Log.i(TAG, "test: (async) fin de flux envoyee")
                }
            }

            @Suppress("DEPRECATION")
            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo,
            ) {
                val count = rendered.incrementAndGet()
                if (count <= 3 || count % 25 == 0) {
                    Log.i(TAG, "test: (async) image ${count - 1} pts=${info.presentationTimeUs} " +
                        "taille=${info.size} drapeaux=0x" + "%08x".format(info.flags))
                }
                codec.releaseOutputBuffer(index, useSurface)
            }

            @Suppress("DEPRECATION")
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                Log.i(TAG, "test: (async) format de sortie $format")
            }

            override fun onError(codec: MediaCodec, failure: MediaCodec.CodecException) {
                Log.e(TAG, "test: (async) erreur codec code=${failure.errorCode} " +
                    "recuperable=${failure.isRecoverable} diagnostic=${failure.diagnosticInfo}")
            }
        }
    }

    private fun drainAsync(
        codec: MediaCodec,
        fed: AtomicInteger,
        rendered: AtomicInteger,
        total: Int,
        status: (String) -> Unit,
    ): Int {
        val done = CountDownLatch(1)
        val watcher = Thread {
            val stopAt = SystemClock.uptimeMillis() + MAX_RUN_MS
            var lastRendered = -1
            var steadyTicks = 0
            while (SystemClock.uptimeMillis() < stopAt && steadyTicks < 150) {
                Thread.sleep(20)
                val count = rendered.get()
                steadyTicks = if (count == lastRendered && fed.get() >= total) steadyTicks + 1 else 0
                lastRendered = count
            }
            done.countDown()
        }
        watcher.start()
        done.await(MAX_RUN_MS + 5_000L, TimeUnit.MILLISECONDS)
        watcher.interrupt()
        status("Test clair asynchrone : ${rendered.get()} images / ${fed.get()} envoyees")
        return rendered.get()
    }


    /**
     * Test a deux reglages : on peut laisser le MediaExtractor fournir le MediaFormat (csd-0,
     * csd-1, max-input-size, frame-rate...) et/ou les octets des echantillons, tout en gardant
     * NOTRE pompe. Cela discrimine les trois causes restantes : format de configuration,
     * octets des echantillons, mecanique de pompage.
     */
    private fun runHybride(
        file: String,
        codecName: String,
        track: Fmp4.Track,
        ourSamples: List<Fmp4.Sample>,
        surface: Surface,
        useSurface: Boolean,
        csdMode: String,
        formatSource: String,
        sampleSource: String,
        status: (String) -> Unit,
    ): Int {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var fed = 0
        var rendered = 0
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(file)
            var trackIndex = -1
            var extractorFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                if (extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == "video/avc") {
                    trackIndex = index
                    extractorFormat = extractor.getTrackFormat(index)
                    break
                }
            }
            if (trackIndex < 0 || extractorFormat == null) {
                status("Hybride : pas de piste H.264")
                return 0
            }
            extractor.selectTrack(trackIndex)

            val samples: List<ByteArray> = if (sampleSource == "extracteur") {
                extractorSamples(extractor)
            } else {
                ourSamples.map { it.data }
            }
            Log.i(TAG, "hybride: ${samples.size} echantillons (source=$sampleSource), " +
                "format=${if (formatSource == "extracteur") "MediaExtractor" else "nous ($csdMode)"}")

            val format: MediaFormat = if (formatSource == "extracteur") {
                extractorFormat
            } else {
                val built = MediaFormat.createVideoFormat("video/avc", track.width, track.height)
                NativeDashFlow.applyCsd(built, track, csdMode)
                built
            }

            codec = MediaCodec.createByCodecName(codecName)
            codec.configure(format, if (useSurface) surface else null, null, 0)
            codec.start()
            Log.i(TAG, "hybride: $codecName configure, sortie ${codec.outputFormat}")

            val info = MediaCodec.BufferInfo()
            val input = ByteBuffer.allocate(1 shl 20)
            var next = 0
            var idleOut = 0
            var lastPts = -1L
            var eosSent = false
            var eosSeen = false
            val wallBase = SystemClock.uptimeMillis()
            while (true) {
                if (next < samples.size) {
                    val index = codec.dequeueInputBuffer(20_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: break
                        val payload = samples[next]
                        buffer.clear()
                        buffer.put(payload)
                        val pts = monotonicPts(next * 40_000L, lastPts)
                        lastPts = pts
                        codec.queueInputBuffer(index, 0, payload.size, pts, 0)
                        fed++
                        next++
                    }
                }
                if (!eosSent && next >= samples.size) {
                    val index = codec.dequeueInputBuffer(20_000)
                    if (index >= 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 20_000)
                when {
                    out >= 0 -> {
                        idleOut = 0
                        rendered++
                        if (rendered <= 3 || rendered % 50 == 0) {
                            Log.i(TAG, "hybride: image ${rendered - 1} pts=${info.presentationTimeUs} " +
                                "taille=${info.size} drapeaux=0x" + "%08x".format(info.flags))
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eosSeen = true
                        codec.releaseOutputBuffer(out, useSurface)
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                        Log.i(TAG, "hybride: format de sortie ${codec.outputFormat}")
                    else -> idleOut++
                }
                if (eosSeen || idleOut > 250) break
                if (SystemClock.uptimeMillis() - wallBase > MAX_RUN_MS) break
            }
            status("Hybride format=$formatSource echantillons=$sampleSource : $rendered / $fed")
        } catch (t: Throwable) {
            Log.e(TAG, "hybride: echec ${t::class.java.simpleName} : ${t.message}")
            status("Hybride : echec ${t::class.java.simpleName} : ${t.message}")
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
                extractor?.release()
            } catch (_: Throwable) {
            }
            Log.i(TAG, "hybride: envoyes=$fed rendues=$rendered")
        }
        return rendered
    }

    /** Echantillons tels que le MediaExtractor les lit (gabarit : notre pompe les recoit). */
    private fun extractorSamples(extractor: MediaExtractor): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val buffer = ByteBuffer.allocate(1 shl 20)
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                break
            }
            val payload = ByteArray(size)
            buffer.position(0)
            buffer.get(payload)
            out.add(payload)
            extractor.advance()
            if (out.size >= 400) {
                break
            }
        }
        Log.i(TAG, "hybride: ${out.size} echantillons lus par l'extracteur, premier = " +
            NativeLicense.toHex(out.firstOrNull()?.copyOf(16) ?: ByteArray(0)))
        return out
    }

    // ----------------------------------------------------------------- voie canonique

    /** MediaExtractor + MediaCodec : ce que fait un lecteur classique, sans notre lecture de boites. */
    private fun runExtractor(
        file: String,
        codecName: String,
        surface: Surface,
        useSurface: Boolean,
        status: (String) -> Unit,
    ): Int {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var fed = 0
        var rendered = 0
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(file)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                Log.i(TAG, "extractor: piste $index mime=$mime")
                if (mime == "video/avc" && trackIndex < 0) {
                    trackIndex = index
                    format = extractor.getTrackFormat(index)
                }
            }
            if (trackIndex < 0 || format == null) {
                status("Extracteur : aucune piste H.264")
                return 0
            }
            extractor.selectTrack(trackIndex)
            Log.i(TAG, "extractor: format piste = $format")

            codec = if (codecName == "auto") {
                MediaCodec.createDecoderByType("video/avc")
            } else {
                MediaCodec.createByCodecName(codecName)
            }
            codec.configure(format, if (useSurface) surface else null, null, 0)
            Log.i(TAG, "extractor: $codecName configure avec le format du MediaExtractor")
            codec.start()
            Log.i(TAG, "extractor: format de sortie ${codec.outputFormat}")

            val buffer = MediaCodec.BufferInfo()
            var eosSent = false
            var eosSeen = false
            var idleOut = 0
            val wallBase = SystemClock.uptimeMillis()
            while (true) {
                if (!eosSent) {
                    val inputIndex = codec.dequeueInputBuffer(20_000)
                    if (inputIndex >= 0) {
                        val target = codec.getInputBuffer(inputIndex)
                        if (target == null) {
                            Log.w(TAG, "extractor: tampon d'entree nul : arret")
                            break
                        }
                        val size = extractor.readSampleData(target, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                            Log.i(TAG, "extractor: $fed echantillons lus, fin de flux envoyee")
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.getSampleTime(), 0)
                            fed++
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(buffer, 20_000)
                when {
                    out >= 0 -> {
                        idleOut = 0
                        rendered++
                        if (rendered <= 3 || rendered % 25 == 0) {
                            Log.i(TAG, "extractor: image ${rendered - 1} " +
                                "pts=${buffer.presentationTimeUs} taille=${buffer.size} drapeaux=0x" +
                                "%08x".format(buffer.flags))
                        }
                        if (buffer.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            eosSeen = true
                        }
                        codec.releaseOutputBuffer(out, useSurface)
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleOut = 0
                        Log.i(TAG, "extractor: format de sortie ${codec.outputFormat}")
                    }
                    else -> idleOut++
                }
                if (eosSeen || (eosSent && idleOut > 250)) {
                    break
                }
                if (SystemClock.uptimeMillis() - wallBase > MAX_RUN_MS) {
                    Log.w(TAG, "extractor: fin sur timeout")
                    break
                }
            }
            status("Extracteur $codecName : $rendered images / $fed echantillons")
        } catch (t: Throwable) {
            Log.e(TAG, "extractor: echec ${t::class.java.simpleName} : ${t.message}")
            status("Extracteur : echec ${t::class.java.simpleName} : ${t.message}")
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
                extractor?.release()
            } catch (_: Throwable) {
            }
            Log.i(TAG, "extractor: echantillons=$fed rendues=$rendered")
        }
        return rendered
    }

    // ----------------------------------------------------------------- temoin de reference

    /** Le lecteur du systeme lit ce fichier sans difficulte : il sert de temoin. */
    private fun runPlayer(
        surface: Surface,
        file: String,
        useSurface: Boolean,
        status: (String) -> Unit,
    ): Int {
        var player: MediaPlayer? = null
        var failure: String? = null
        try {
            player = MediaPlayer()
            player.setDataSource(file)
            player.setSurface(surface)
            player.setOnErrorListener { _, what, extra ->
                failure = "what=$what extra=$extra"
                Log.e(TAG, "player: erreur what=$what extra=$extra")
                true
            }
            player.setOnInfoListener { _, what, extra ->
                Log.i(TAG, "player: info what=$what extra=$extra")
                false
            }
            player.setOnCompletionListener { Log.i(TAG, "player: lecture terminee") }
            player.prepare()
            player.start()
            Log.i(TAG, "player: prepare, duree=${player.duration} ms video=" +
                "${player.videoWidth}x${player.videoHeight}")
            var ticks = 0
            var position = 0
            while (ticks < 12 && player != null) {
                Thread.sleep(1_000)
                position = player.currentPosition
                ticks++
                Log.i(TAG, "player: $ticks s -> position ${position} ms")
                if (position <= 0) {
                    break
                }
            }
            status(if (failure != null) "Lecteur systeme : erreur $failure"
            else "Lecteur systeme : ${position} ms parcourus en $ticks s")
            return position
        } catch (t: Throwable) {
            Log.e(TAG, "player: echec ${t::class.java.simpleName} : ${t.message}")
            status("Lecteur systeme : echec ${t::class.java.simpleName}")
            return 0
        } finally {
            try {
                player?.release()
            } catch (_: Throwable) {
            }
        }
    }

    /** Le decodeur rejette les horodatages qui reculent : on les remonte a la valeur precedente. */
    private fun monotonicPts(candidate: Long, previous: Long): Long =
        if (candidate > previous) candidate else previous + 40_000L

    private fun presentationTimeUs(sample: Fmp4.Sample, unitsBase: Long): Long {
        val units = sample.units - unitsBase
        val scaled = units * 1_000_000L
        return if (sample.timescale > 0) scaled / sample.timescale else scaled
    }
}
