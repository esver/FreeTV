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

/**
 * Lecteur de boites ISO BMFF (MP4) minimal, adapte aux fragments DASH de Free :
 * un segment d'initialisation (ftyp+moov) puis des segments media (styp+sidx+moof+mdat).
 *
 * Observations fait sur de vrais segments live Free (representation 381, 896x504@1,6M) :
 *  - l'entree stsd du moov est `encv` (echantillon chiffre) avec `sinf`/`frma` = avc1,
 *    `schi`/`tenc` (chiffrement CENC) et `avcC` (SPS/PPS) : csd-0 de MediaCodec ;
 *  - dans chaque `traf` : tfhd, tfdt (version 1, 64 bits, egal a la valeur $Time$ du
 *    manifeste, timescale 90000), trun (flags 0xE01 : data_offset + taille + drapeaux +
 *    decalage de composition), sbgp/sgpd de type `seig` qui porte le cenc:default_KID,
 *    saiz (24 octets d'information par echantillon) et senc ;
 *  - senc : 24 octets par echantillon = IV complet de 16 octets, puis 2 octets (nombre de
 *    sous-echantillons), 2 octets (octets clairs), 4 octets (octets chiffres). Le sel est
 *    constant et la 2eme moitie de l'IV est un compteur : l'IV n'a donc pas a etre reconstruit ;
 *  - les echantillons sont en format AVCC (taille de NAL sur 4 octets, lengthSizeMinusOne = 3),
 *    ce que le decodeur H.264 de MediaCodec accepte tel quel.
 *
 * Aucun dechiffrement n'est fait ici : les echantillons sont transmis tels quels, chiffres, a
 * MediaCodec avec une session Widevine de l'appareil.
 */
object Fmp4 {

    private const val TAG = "FreeTvWebView"

    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "mvex", "moof", "traf", "edta", "udta", "dinf")

    class Track(
        val trackId: Int,
        val handler: String,
        val codec: String,
        val width: Int,
        val height: Int,
        val csd: ByteArray?,
        val sps: ByteArray?,
        val pps: ByteArray?,
        val timescale: Long,
        /** AudioSpecificConfig (descripteur 0x05 de `esds`) : csd-0 attendu par audio/mp4a-latm. */
        val audioConfig: ByteArray? = null,
        val sampleRate: Int = 0,
        val channelCount: Int = 0,
    ) {
        val isVideo: Boolean get() = handler == "vide"
        val isAudio: Boolean get() = handler == "soun"
        fun describe(): String =
            "piste $trackId handler=$handler codec=$codec ${width}x$height timescale=$timescale " +
                "csd=${csd?.size ?: 0} o, sps=${sps?.size ?: 0} o, pps=${pps?.size ?: 0} o" +
                if (audioConfig != null) {
                    ", aac=${audioConfig.size} o, echantillonnage=$sampleRate, canaux=$channelCount"
                } else {
                    ""
                }
    }

    /** Informations de chiffrement declarees dans le fragment. */
    class CryptoDefaults(val kidHex: String?, val ivSize: Int) {
        fun describe(): String = "kid=${kidHex ?: "-"} ivSize=$ivSize"
    }

    class Init(val tracks: List<Track>, val defaults: CryptoDefaults)

    /** Echantillon (image) reste chiffre, pret pour queueSecureInputBuffer. */
    class Sample(
        val data: ByteArray,
        val iv: ByteArray,
        val kidHex: String?,
        val clearBytes: Int,
        val encryptedBytes: Int,
        /**
         * Temps de presentation dans l'echelle de la piste (90 000). Les flux Free utilisent une
         * base absolue proche de l'epoch (1,6e14) : multiplier directement par 1 000 000 deborde
         * un Long et produit des horodatages absurdes. La conversion en microsecondes est donc
         * faite par le lecteur, apres soustraction du premier echantillon.
         */
        val units: Long,
        val timescale: Long,
        /** Drapeaux de l'entree trun (sert a reconnaitre une image synchrone). */
        val flags: Int,
    ) {
        val isSync: Boolean get() = flags and 0x001C0000 == 0 && (flags shr 28) and 0x03 == 0
    }

    // ------------------------------------------------------------ lecture des boites

    private class Box(val type: String, val start: Int, val body: Int, val end: Int)

    private fun u8(data: ByteArray, at: Int): Int = data[at].toInt() and 0xFF
    private fun u16(data: ByteArray, at: Int): Int = (u8(data, at) shl 8) or u8(data, at + 1)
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

    private fun fourcc(data: ByteArray, at: Int): String {
        if (at + 4 > data.size) {
            return ""
        }
        return String(CharArray(4) { index -> (data[at + index].toInt() and 0xFF).toChar() })
    }

    private fun printable(text: String): Boolean = text.length == 4 && text.all { it.code in 0x20..0x7E }

    /** Enumere les boites d'une plage. S'arrete proprement si la structure est invalide. */
    private fun boxes(data: ByteArray, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var pos = from
        while (pos + 8 <= to) {
            var size = u32(data, pos)
            val type = fourcc(data, pos + 4)
            var body = pos + 8
            if (size == 1L) {
                if (pos + 16 > to) {
                    break
                }
                size = u64(data, pos + 8)
                body = pos + 16
            }
            if (size == 0L) {
                size = (to - pos).toLong()
            }
            if (size < 8 || size > (to - pos) || !printable(type)) {
                Log.w(TAG, "mp4: structure de boite invalide a l'offset $pos ($type) : arret")
                break
            }
            out.add(Box(type, pos, body, (pos + size).toInt()))
            pos += size.toInt()
        }
        return out
    }

    private fun children(data: ByteArray, box: Box): List<Box> =
        if (box.type in CONTAINERS) boxes(data, box.body, box.end) else emptyList()

    /**
     * Trouve une boite par signature (avcC, frma, tenc, ...).
     *
     * Utilise parce que l'entree `encv` de Free n'a pas la taille fixe du VideoSampleEntry
     * normalise : 12 octets de remplissage se trouvent avant les champs largeur/hauteur, ce
     * qui decale les sous-boites. On cherche donc la signature plutot qu'un offset.
     */
    private fun findBySignature(data: ByteArray, from: Int, to: Int, signature: String): Box? {
        var pos = from
        while (pos + 4 <= to) {
            if (fourcc(data, pos) == signature && pos >= from + 4) {
                val start = pos - 4
                val size = u32(data, start)
                if (size in 8L..(to - start)) {
                    return Box(signature, start, pos + 4, (start + size).toInt())
                }
            }
            pos++
        }
        return null
    }

    // ------------------------------------------------------------ segment d'initialisation

    fun parseInit(init: ByteArray): Init {
        val tracks = ArrayList<Track>()
        var kidHex: String? = null
        var ivSize = 0

        for (moov in boxes(init, 0, init.size).filter { it.type == "moov" }) {
            for (trak in children(init, moov).filter { it.type == "trak" }) {
                tracks.add(parseTrack(init, trak))
            }
            val tenc = findBySignature(init, moov.start, moov.end, "tenc")
            if (tenc != null) {
                val parsed = parseTenc(init, tenc)
                if (parsed.first != null) {
                    kidHex = parsed.first
                }
                ivSize = parsed.second
            }
        }
        for (track in tracks) {
            Log.i(TAG, "mp4: ${track.describe()}")
        }
        Log.i(TAG, "mp4: defauts init (tenc) : ${CryptoDefaults(kidHex, ivSize).describe()}")
        // Un fragment audio n'a ni csd video ni sps : sans cette condition la piste `soun`
        // etait ecartee ici et l'audio ne demarrait jamais.
        val usable = tracks.filter { it.csd != null || it.sps != null || it.audioConfig != null }
        return Init(usable, CryptoDefaults(kidHex, ivSize))
    }

    private fun parseTrack(data: ByteArray, trak: Box): Track {
        var trackId = 0
        var handler = "?"
        var codec = "?"
        var width = 0
        var height = 0
        var timescale = 90_000L
        var csd: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var audioConfig: ByteArray? = null
        var sampleRate = 0
        var channelCount = 0
        var stsd: Box? = null

        walk(data, trak) { box ->
            when (box.type) {
                // tkhd : identifiant de piste a +12 (version 0), largeur/hauteur en fin de boite
                "tkhd" -> {
                    val version = u8(data, box.body)
                    val idAt = if (version == 1) box.body + 20 else box.body + 12
                    if (idAt + 4 <= box.end) {
                        trackId = u32(data, idAt).toInt()
                    }
                    if (box.end - 8 >= box.body) {
                        width = (u32(data, box.end - 8) shr 16).toInt()
                        height = (u32(data, box.end - 4) shr 16).toInt()
                    }
                }
                "mdhd" -> {
                    val version = u8(data, box.body)
                    val at = if (version == 1) box.body + 20 else box.body + 12
                    if (at + 4 <= box.end) {
                        timescale = u32(data, at)
                    }
                }
                "hdlr" -> if (box.body + 12 <= box.end) {
                    handler = fourcc(data, box.body + 8)
                }
                "stsd" -> stsd = box
            }
        }

        val entry = stsd?.let { boxes(data, it.body + 8, it.end).firstOrNull() }
        if (entry != null) {
            // Le codec reel est dans sinf/frma (l'entree stsd s'appelle encv quand le contenu est chiffre).
            findBySignature(data, entry.start, entry.end, "frma")?.let { codec = fourcc(data, it.body) }
            val avcC = findBySignature(data, entry.start, entry.end, "avcC")
                ?: findBySignature(data, entry.start, entry.end, "hvcC")
            if (avcC != null) {
                csd = data.copyOfRange(avcC.body, avcC.end)
                if (avcC.type == "avcC") {
                    val records = avcRecords(data, avcC)
                    sps = records.first
                    pps = records.second
                }
                if (codec == "?") {
                    codec = if (avcC.type == "avcC") "avc1" else "hvc1"
                }
            }
            // Piste audio : le descripteur esds porte l'AudioSpecificConfig (ISO 14496-1).
            val esds = findBySignature(data, entry.start, entry.end, "esds")
            if (esds != null) {
                var asc = esdsDecoderConfig(data, esds)
                if (asc == null) {
                    asc = esdsDecoderConfigScan(data, esds)
                    if (asc != null) {
                        Log.i(TAG, "mp4: esds: descripteurs hors spec, AudioSpecificConfig " +
                            "trouve par repli (${asc.size} o)")
                    }
                }
                if (asc != null) {
                    audioConfig = asc
                    val header = audioHeader(asc)
                    if (header != null) {
                        sampleRate = header.sampleRate
                        channelCount = header.channelCount
                    }
                    if (codec == "?") {
                        codec = "mp4a"
                    }
                } else {
                    Log.w(TAG, "mp4: esds sans AudioSpecificConfig (${esds.end - esds.body} o) " +
                        hexOf(data.copyOfRange(esds.body, esds.end)))
                }
            }
        }
        if (width == 0 || height == 0) {
            val tkhd = children(data, trak).firstOrNull { it.type == "tkhd" }
            if (tkhd != null && tkhd.end - 8 >= tkhd.body) {
                width = (u32(data, tkhd.end - 8) shr 16).toInt()
                height = (u32(data, tkhd.end - 4) shr 16).toInt()
            }
        }
        return Track(
            trackId, handler, codec, width, height, csd, sps, pps, timescale,
            audioConfig, sampleRate, channelCount,
        )
    }

    /**
     * esds : en-tete (version + drapeaux) puis arbre de descripteurs ISO 14496-1.
     * Longueur de descripteur encodee sur 1 a 4 octets (bit de continuation 0x80).
     * On remonte jusqu'au descripteur 0x05 (DecoderSpecificInfo) : ses octets sont
     * exactement l'AudioSpecificConfig a donner en csd-0 au decodeur AAC.
     */
    private fun esdsDecoderConfig(data: ByteArray, esds: Box): ByteArray? {
        var pos = esds.body + 4
        while (pos + 2 <= esds.end) {
            val tag = u8(data, pos)
            pos++
            var byte = u8(data, pos)
            var length = byte and 0x7F
            var extra = 0
            while (byte and 0x80 != 0 && extra < 4 && pos + 1 <= esds.end) {
                pos++
                byte = u8(data, pos)
                length = (length shl 7) or (byte and 0x7F)
                extra++
            }
            pos++
            if (length <= 0 || pos + length > esds.end) {
                return null
            }
            if (tag == 0x05) {
                return data.copyOfRange(pos, pos + length)
            }
            if (tag == 0x03) {
                pos += 3                       // ES_ID (2) + drapeaux (1) : aucun champ optionnel ici
            } else if (tag == 0x04) {
                // Partie fixe : objet/stream/buffer/bitrates = 13 octets. Chez Free la longueur
                // declaree vaut 0x11 = 17 : elle inclut deja les 4 octets du sous-descripteur 0x05
                // et le compteur d'enfants n'est pas ecrit. On avance donc sur la partie fixe,
                // puis on ne saute le compteur que s'il est vraiment la.
                pos += minOf(length, 13)
                if (pos < esds.end && u8(data, pos) != 0x05 && u8(data, pos) != 0x06) {
                    pos++                      // countOfSubClassInstances
                }
            } else {
                pos += length                  // 0x06 (SLConfig) et suivants : on saute
            }
        }
        return null
    }

    /**
     * En-tete AudioSpecificConfig (ISO 14496-3 1.6.2.2) : type d'objet (5 bits, echappement 31),
     * index d'echantillonnage sur 4 bits (15 = frequence ecrite sur 24 bits), canaux sur 4 bits,
     * puis extensionFlag et l'extension SBR (HE-AAC) : le debit rendu vaut alors celui de
     * l'extension, le coeur tournant a la moitie.
     *
     * L'index d'echantillonnage fait 4 bits et non 6 : l'en-tete 13 10 des pistes audio de Free
     * est un AAC-LC 24 000 Hz / 2 canaux parfaitement conforme, ce que confirme la duree de ses
     * echantillons (3 840 unites pour un timescale de 90 000, soit 1 024 images a 24 kHz).
     */
    class AudioHeader(
        val objectType: Int,
        val sampleRate: Int,
        val channelCount: Int,
        val coreRate: Int = 0,
        val heAac: Boolean = false,
    )

    private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000,
        22050, 16000, 12000, 11025, 8000, 7350)

    /** Index d'echantillonnage : 4 bits, 15 = frequence explicite sur 24 bits. */
    private fun readSamplingRate(data: ByteArray, cursor: IntArray): Int {
        val index = readBits(data, cursor, 4)
        if (index < 0) {
            return -1
        }
        if (index in SAMPLE_RATES.indices) {
            return SAMPLE_RATES[index]
        }
        if (index == 15) {
            return readBits(data, cursor, 24)
        }
        return -1
    }

    fun audioHeader(asc: ByteArray): AudioHeader? {
        if (asc.size < 2) {
            return null
        }
        val cursor = intArrayOf(0)
        var objectType = readBits(asc, cursor, 5)
        if (objectType == 31) {
            objectType = 32 + readBits(asc, cursor, 6)
        }
        if (objectType !in 1..40) {
            return null
        }
        val coreRate = readSamplingRate(asc, cursor)
        val channelCount = readBits(asc, cursor, 4)
        if (coreRate <= 0 || channelCount <= 0) {
            return null
        }
        var rate = coreRate
        var heAac = false
        val extension = if (cursor[0] < asc.size * 8) readBits(asc, cursor, 1) else 0
        if (extension == 1) {
            val sbr = readBits(asc, cursor, 1)
            if (sbr == 1) {
                val extended = readSamplingRate(asc, cursor)
                if (extended > 0) {
                    rate = extended
                    heAac = true
                }
            }
        }
        return AudioHeader(objectType, rate, channelCount, coreRate, heAac)
    }

    private fun readBits(data: ByteArray, cursor: IntArray, count: Int): Int {
        var value = 0
        repeat(count) {
            val byte = cursor[0] / 8
            if (byte >= data.size) {
                return -1
            }
            value = (value shl 1) or ((data[byte].toInt() shr (7 - cursor[0] % 8)) and 1)
            cursor[0]++
        }
        return value
    }

    /**
     * Repli : le walk strict echoue des qu'un descripteur sort de la spec. On balaie alors le
     * corps de l'esds a la recherche d'un descripteur 0x05 (DecoderSpecificInfo) dont le contenu
     * se lit comme un AudioSpecificConfig plausible.
     */
    private fun esdsDecoderConfigScan(data: ByteArray, esds: Box): ByteArray? {
        var pos = esds.body + 4
        while (pos + 3 <= esds.end) {
            if (u8(data, pos) == 0x05) {
                val length = u8(data, pos + 1)
                if (length in 2..64 && pos + 2 + length <= esds.end) {
                    val candidate = data.copyOfRange(pos + 2, pos + 2 + length)
                    if (audioHeader(candidate) != null) {
                        return candidate
                    }
                }
            }
            pos++
        }
        return null
    }


    /** Index d'echantillonnage (4 bits, 15 = frequence explicite sur 24 bits). */
    private fun rateFields(sampleRate: Int): List<Pair<Int, Int>> {
        val index = SAMPLE_RATES.indexOf(sampleRate)
        return if (index >= 0) listOf(index to 4) else listOf(15 to 4, sampleRate to 24)
    }

    /** Ecrit chaque champ sur le nombre de bits demande, puis complete le dernier octet. */
    private fun packBits(fields: List<Pair<Int, Int>>): ByteArray {
        val bits = ArrayList<Int>()
        for ((value, bitCount) in fields) {
            for (shift in bitCount - 1 downTo 0) {
                bits.add((value shr shift) and 1)
            }
        }
        val bytes = ByteArray((bits.size + 7) / 8)
        for ((position, bit) in bits.withIndex()) {
            if (bit != 0) {
                bytes[position / 8] =
                    (bytes[position / 8].toInt() or (1 shl (7 - position % 8))).toByte()
            }
        }
        return bytes
    }

    /**
     * AudioSpecificConfig canonique (ISO 14496-3 1.6.2.2) pour un AAC sans extension : objectType
     * (5 bits), index d'echantillonnage (4 bits) ou 15 + frequence (24 bits), channelConfig
     * (4 bits), puis GASpecificConfig a zero (3 bits). 48 000 Hz / 2 canaux donne 11 90 et
     * 24 000 Hz / 2 canaux donne 13 10, l'en-tete reel des pistes audio de Free.
     */
    fun buildAudioConfig(objectType: Int, sampleRate: Int, channelCount: Int): ByteArray =
        packBits(listOf(objectType to 5) + rateFields(sampleRate) + listOf(channelCount to 4, 0 to 3))

    /**
     * AudioSpecificConfig HE-AAC v1 (signalement explicite compatible AAC-LC) : coeur a
     * `coreRate`, extension SBR rendue a `outputRate`. A essayer quand un echantillon dure
     * 2 048 images alors que l'en-tete du fichier en annonce 1 024.
     */
    fun buildHeAacConfig(coreRate: Int, outputRate: Int, channelCount: Int): ByteArray =
        packBits(listOf(2 to 5) + rateFields(coreRate) + listOf(channelCount to 4, 1 to 1, 1 to 1) +
            rateFields(outputRate) + listOf(5 to 5, 0 to 1, 0 to 3))

    /** Un csd-0 possible pour le decodeur AAC, avec son origine et les reglages deduits. */
    class AudioConfig(
        val bytes: ByteArray,
        val source: String,
        val sampleRate: Int,
        val channelCount: Int,
    )

    /**
     * Candidats csd-0, du plus fidele au fichier au plus reconstruit, tries du plus probable au
     * moins probable et deduppliques par octets. Le brut est ce que Shaka/ExoPlayer transmettent
     * tel quel ; les candidats « mesure » viennent de la duree reelle d'un echantillon, qui
     * distingue 24 kHz (1 024 images), 48 kHz (1 024) et HE-AAC 48 kHz (2 048, coeur a 24 kHz).
     *
     * @param sampleUnits duree moyenne d'un echantillon audio, dans l'echelle `timescale`
     */
    fun audioConfigs(
        esdsConfig: ByteArray?, codecs: String?, sampleRate: Int, channelCount: Int,
        sampleUnits: Long = 0L, timescale: Long = 90_000L,
    ): List<AudioConfig> {
        val out = ArrayList<AudioConfig>()

        fun add(bytes: ByteArray, source: String, rate: Int, channels: Int) {
            if (rate <= 0 || channels <= 0 || out.any { it.bytes.contentEquals(bytes) }) {
                return
            }
            out.add(AudioConfig(bytes, source, rate, channels))
        }

        val raw = esdsConfig
        val strict = raw?.let { audioHeader(it) }
        if (raw != null && strict == null) {
            Log.w(TAG, "mp4: AudioSpecificConfig illisible (${raw.size} o) : candidats reconstruits")
        }
        val channels = if (channelCount > 0) channelCount else strict?.channelCount ?: 2

        val fallbackRate = if (sampleRate > 0) sampleRate else strict?.sampleRate ?: 48_000
        val objectType = codecs?.split('.')?.getOrNull(2)?.toIntOrNull()?.takeIf { it in 1..40 } ?: 2

        // 1. Ce que dit le fichier.
        if (raw != null && strict != null) {
            add(raw, "esds", strict.sampleRate, strict.channelCount)
            if (strict.heAac) {
                add(buildHeAacConfig(strict.coreRate / 2, strict.sampleRate, channels),
                    "esds HE-AAC", strict.sampleRate, channels)
            }
        }
        // 2. Ce que dit la duree mesuree des echantillons (le packager peut annoncer 40.2
        //    alors que le flux est HE-AAC, ou une frequence differente de l'en-tete).
        if (sampleUnits > 0 && timescale > 0) {
            val core = nearestRate(1_024.0 * timescale / sampleUnits)
            val extended = nearestRate(2_048.0 * timescale / sampleUnits)
            core?.let {
                add(buildAudioConfig(2, it, channels), "mesure ${sampleUnits}u -> AAC-LC $it Hz", it, channels)
            }
            if (extended != null && extended >= 16_000 && extended != core) {
                add(buildHeAacConfig(extended / 2, extended, channels),
                    "mesure ${sampleUnits}u -> HE-AAC $extended Hz", extended, channels)
            }
        }
        // 3. Ce que dit le manifeste, puis l'en-tete brut tel quel (Shaka/ExoPlayer).
        add(buildAudioConfig(objectType, fallbackRate, channels), "manifeste", fallbackRate, channels)
        if (raw != null) {
            add(raw, "esds brut", fallbackRate, channels)
        }
        return out
    }

    /** Frequence ISO la plus proche de `value`, si l'ecart reste petit (mesure exploitable). */
    private fun nearestRate(value: Double): Int? {
        var best = 0
        var bestGap = Double.MAX_VALUE
        for (candidate in SAMPLE_RATES) {
            val gap = Math.abs(candidate - value) / value
            if (gap < bestGap) {
                bestGap = gap
                best = candidate
            }
        }
        return if (best > 0 && bestGap <= 0.15) best else null
    }

    private fun hexOf(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }

    /**
     * avcC : sort les enregistrements SPS et PPS (le premier de chaque), a l'exclusion de
     * l'extension qui suit eventuellement les PPS (chromaInfo/profondeurs, 4 octets chez Free).
     */
    private fun avcRecords(data: ByteArray, avcC: Box): Pair<ByteArray?, ByteArray?> {
        var pos = avcC.body
        if (pos + 6 > avcC.end) {
            return Pair(null, null)
        }
        val numSps = u8(data, pos + 5) and 0x1F
        pos += 6
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (index in 0 until numSps) {
            if (pos + 2 > avcC.end) {
                return Pair(sps, pps)
            }
            val length = u16(data, pos)
            pos += 2
            if (length <= 0 || pos + length > avcC.end) {
                return Pair(sps, pps)
            }
            if (sps == null) {
                sps = data.copyOfRange(pos, pos + length)
            }
            pos += length
        }
        if (pos + 1 > avcC.end) {
            return Pair(sps, pps)
        }
        val numPps = u8(data, pos)
        pos += 1
        for (index in 0 until numPps) {
            if (pos + 2 > avcC.end) {
                return Pair(sps, pps)
            }
            val length = u16(data, pos)
            pos += 2
            if (length <= 0 || pos + length > avcC.end) {
                return Pair(sps, pps)
            }
            if (pps == null) {
                pps = data.copyOfRange(pos, pos + length)
            }
            pos += length
        }
        return Pair(sps, pps)
    }

    private fun walk(data: ByteArray, box: Box, visit: (Box) -> Unit) {
        visit(box)
        for (child in children(data, box)) {
            walk(data, child, visit)
        }
    }

    /** tenc : apres version/drapeaux -> 2 reserves, default_Is_crypt, default_IV_size, KID, IV. */
    private fun parseTenc(data: ByteArray, tenc: Box): Pair<String?, Int> {
        val content = tenc.body + 4
        if (content + 4 > tenc.end) {
            return Pair(null, 0)
        }
        val isCrypt = u8(data, content + 2)
        val ivSize = u8(data, content + 3)
        var kidHex: String? = null
        val rest = tenc.end - (content + 4)
        if (isCrypt != 0 && rest >= 16) {
            val kid = data.copyOfRange(content + 4, content + 20)
            if (kid.any { it.toInt() != 0 }) {
                kidHex = NativeLicense.toHex(kid)
            }
        }
        Log.d(TAG, "mp4: tenc brut ${NativeLicense.toHex(data.copyOfRange(tenc.body, tenc.end))}")
        return Pair(kidHex, ivSize)
    }

    // ------------------------------------------------------------ segments media

    /**
     * @param timescale echelle de temps de la piste (celle de `mdhd`, donc aussi de `tfdt` et des
     * durees du `trun`). Le forcer a 90 000 provoque des horodatages non monotones d'un fragment
     * a l'autre quand la piste est a une autre echelle : le decodeur MTK ne rend alors plus
     * une seule image.
     */
    fun readSamples(
        segments: List<ByteArray>,
        manifestKid: String?,
        frameRate: Int,
        timescale: Long = 90_000L,
        segmentUnits: Long = 0L,
    ): List<Sample> {
        val out = ArrayList<Sample>()
        for ((index, segment) in segments.withIndex()) {
            out.addAll(readSegment(segment, manifestKid, frameRate, index, timescale, segmentUnits))
        }
        Log.i(TAG, "mp4: ${out.size} echantillons releves sur ${segments.size} segment(s)")
        return out
    }

    private fun readSegment(
        segment: ByteArray, manifestKid: String?, frameRate: Int, index: Int, timescale: Long,
        segmentUnits: Long,
    ): List<Sample> {
        val samples = ArrayList<Sample>()
        var pendingMoof: Box? = null
        for (box in boxes(segment, 0, segment.size)) {
            when (box.type) {
                "moof" -> pendingMoof = box
                "mdat" -> {
                    val moof = pendingMoof
                    if (moof == null) {
                        Log.w(TAG, "mp4: segment $index : mdat sans moof, ignore")
                        continue
                    }
                    samples.addAll(readMoof(segment, moof, box, manifestKid, frameRate, index,
                        timescale, segmentUnits))
                    pendingMoof = null
                }
            }
        }
        return samples
    }

    private fun readMoof(
        segment: ByteArray, moof: Box, mdat: Box, manifestKid: String?, frameRate: Int, index: Int,
        timescale: Long, segmentUnits: Long,
    ): List<Sample> {
        val out = ArrayList<Sample>()
        for (traf in children(segment, moof).filter { it.type == "traf" }) {
            var trackId = 0
            var baseTime = 0L
            var defaultDuration = 0L
            var defaultSize = 0
            var kidHex = manifestKid
            var trun: Box? = null
            var senc: Box? = null

            for (box in children(segment, traf)) {
                when (box.type) {
                    "tfhd" -> if (box.body + 8 <= box.end) {
                        trackId = u32(segment, box.body + 4).toInt()
                        val flags = (u32(segment, box.body).toInt() and 0xFFFFFF)
                        var cursor = box.body + 8
                        if (flags and 0x000001 != 0) cursor += 8                 // base_data_offset
                        if (flags and 0x000002 != 0 && cursor + 4 <= box.end) cursor += 4  // sample_description_index
                        if (flags and 0x000004 != 0 && cursor + 4 <= box.end) {
                            defaultDuration = u32(segment, cursor)
                            cursor += 4
                        }
                        if (flags and 0x000008 != 0 && cursor + 4 <= box.end) {
                            defaultSize = u32(segment, cursor).toInt()
                            cursor += 4
                        }
                        if (flags and 0x000010 != 0 && cursor + 4 <= box.end) cursor += 4  // default_sample_flags
                        if (flags and 0x020000 != 0) defaultDuration = 0        // duration_is_empty
                    }
                    "tfdt" -> if (box.body + 4 <= box.end) {
                        baseTime = if (u8(segment, box.body) == 1) u64(segment, box.body + 4) else u32(segment, box.body + 4)
                    }
                    "trun" -> trun = box
                    "senc" -> senc = box
                    "sgpd" -> {
                        // sgpd de type "seig" : le cenc:default_KID occupe les 16 derniers octets.
                        if (box.end - 16 >= box.body) {
                            val kid = NativeLicense.toHex(segment.copyOfRange(box.end - 16, box.end))
                            if (kidHex == null) {
                                kidHex = kid
                            } else if (kidHex.replace("-", "").lowercase() != kid) {
                                Log.w(TAG, "mp4: segment $index : KID du fragment ($kid) different de celui " +
                                    "du manifeste ($kidHex) : on garde le manifeste, la licence ne couvrirait pas l'autre")
                            }
                        }
                    }
                    "tenc" -> {
                        val parsed = parseTenc(segment, box)
                        if (parsed.first != null) kidHex = parsed.first
                    }
                }
            }

            val run = trun ?: continue
            if (kidHex == null) {
                Log.w(TAG, "mp4: segment $index : aucun KID connu pour la piste $trackId, abandon")
                continue
            }
            val flags = (u32(segment, run.body).toInt() and 0xFFFFFF)
            val count = u32(segment, run.body + 4).toInt()
            var cursor = run.body + 8
            var dataOffset = mdat.body - moof.start
            if (flags and 0x000001 != 0 && cursor + 4 <= run.end) {
                dataOffset = u32(segment, cursor).toInt()   // relatif au debut du moof
                cursor += 4
            }
            if (flags and 0x000004 != 0 && cursor + 4 <= run.end) cursor += 4   // first_sample_flags

            val encryption = readSenc(segment, senc, count, run, cursor, defaultSize)
            // Duree d'un echantillon : le trun la donne parfois ; sinon le creneau du manifeste
            // reparti entre les echantillons annonces. C'est le cas de l'audio de Free, dont tfhd
            // declare duration_is_empty et dont le trun ne donne que les tailles : sans le creneau
            // (288 000 unites pour 75 echantillons, soit 3 840), les horodatages avance de 6,7 %
            // de trop et l'audio se desynchronise.
            val perSampleUnits = when {
                flags and 0x000100 != 0 -> 0L                 // durees presentes par echantillon
                defaultDuration > 0 -> defaultDuration
                segmentUnits > 0 && count > 0 -> segmentUnits / count
                frameRate > 0 -> timescale / frameRate
                else -> timescale / 25                        // hypothese 25 images/s
            }
            var time = baseTime
            var position = moof.start + dataOffset

            var sample = 0
            val seenFlags = LinkedHashSet<Int>()
            while (sample < count) {
                var duration = perSampleUnits
                var size = defaultSize
                var compositionOffset = 0L
                var sampleFlags = 0
                if (flags and 0x000100 != 0 && cursor + 4 <= run.end) {
                    duration = u32(segment, cursor)
                    cursor += 4
                }
                if (flags and 0x000200 != 0 && cursor + 4 <= run.end) {
                    size = u32(segment, cursor).toInt()
                    cursor += 4
                }
                if (flags and 0x000400 != 0 && cursor + 4 <= run.end) {
                    sampleFlags = u32(segment, cursor).toInt()
                    cursor += 4
                }
                if (flags and 0x000800 != 0 && cursor + 4 <= run.end) {
                    compositionOffset = u32(segment, cursor)
                    cursor += 4
                }
                if (size <= 0 || position + size > mdat.end) {
                    Log.w(TAG, "mp4: segment $index : echantillon $sample hors donnees (taille $size a $position, mdat fin ${mdat.end}) : arret")
                    break
                }
                val entry = encryption.getOrNull(sample)
                val iv = entry?.iv ?: ByteArray(16)
                val clear = entry?.clearBytes ?: 0
                val encrypted = if (entry != null) entry.encryptedBytes else size
                out.add(
                    Sample(
                        data = segment.copyOfRange(position, position + size),
                        iv = if (iv.size == 16) iv else iv.copyOf(16),
                        kidHex = kidHex,
                        clearBytes = clear,
                        encryptedBytes = encrypted,
                        units = time + compositionOffset,
                        timescale = timescale,
                        flags = sampleFlags,
                    )
                )
                position += size
                time += duration
                sample++
                seenFlags += sampleFlags
            }
            val syncCount = out.count { it.isSync }
            Log.i(TAG, "mp4: segment $index piste=$trackId echantillons=${out.size} base=$baseTime " +
                "kid=$kidHex duree=${perSampleUnits}u synchrones=$syncCount drapeaux=" +
                seenFlags.joinToString(", ") { "0x%08x".format(it) })
        }
        return out
    }

    private class EncryptionEntry(val iv: ByteArray, val clearBytes: Int, val encryptedBytes: Int)

    /**
     * senc : le contenu est compose de blocs de taille egale par echantillon.
     *
     * Trois presentations sont acceptees, dans l'ordre de probabilite :
     *  1. IV(16) + nb de sous-echantillons(2) + clairs(2) + chiffres(4)  <- format rencontre chez Free
     *  2. IV + clairs(2) + chiffres(4)
     *  3. IV seul : echantillon entierement chiffre (motif 1:0)
     * La presentation retenue est celle dont la somme clair+chiffre correspond aux tailles du trun.
     */
    private fun readSenc(
        segment: ByteArray, senc: Box?, count: Int, run: Box, trunCursor: Int, defaultSize: Int,
    ): List<EncryptionEntry> {
        if (senc == null || count <= 0) {
            return emptyList()
        }
        val payloadStart = senc.body + 8      // apres version/drapeaux + nombre d'echantillons
        val payload = senc.end - payloadStart
        if (payload < count) {
            Log.w(TAG, "mp4: senc trop court ($payload octets pour $count echantillons)")
            return emptyList()
        }
        val stride = payload / count
        val sizes = ArrayList<Int>()
        var cursor = trunCursor
        val flags = u32(segment, run.body).toInt() and 0xFFFFFF
        for (i in 0 until count) {
            var size = defaultSize
            if (flags and 0x000100 != 0 && cursor + 4 <= run.end) cursor += 4
            if (flags and 0x000200 != 0 && cursor + 4 <= run.end) {
                size = u32(segment, cursor).toInt()
                cursor += 4
            }
            if (flags and 0x000400 != 0 && cursor + 4 <= run.end) cursor += 4
            if (flags and 0x000800 != 0 && cursor + 4 <= run.end) cursor += 4
            sizes.add(size)
        }

        for (tail in intArrayOf(8, 6)) {
            if (stride <= tail) {
                continue
            }
            val ivSize = stride - tail
            if (ivSize !in 8..16) {
                continue
            }
            val out = ArrayList<EncryptionEntry>()
            var consistent = true
            for (i in 0 until count) {
                val at = payloadStart + i.toLong() * stride
                if (at + stride > senc.end) {
                    consistent = false
                    break
                }
                val iv = segment.copyOfRange(at.toInt(), (at + ivSize).toInt())
                val clear: Int
                val encrypted: Int
                if (tail == 8) {
                    clear = u16(segment, (at + ivSize + 2).toInt())
                    encrypted = u32(segment, (at + ivSize + 4).toInt()).toInt()
                } else {
                    clear = u16(segment, (at + ivSize).toInt())
                    encrypted = u32(segment, (at + ivSize + 2).toInt()).toInt()
                }
                val expected = sizes[i]
                if (expected > 0 && clear + encrypted != expected) {
                    consistent = false
                    break
                }
                out.add(EncryptionEntry(iv, clear, encrypted))
            }
            if (consistent && out.isNotEmpty()) {
                Log.d(TAG, "mp4: senc lu en IV($ivSize)+$tail octets par echantillon")
                return out
            }
        }

        // Dernier cas : echantillon entierement chiffre, IV = tout le bloc.
        Log.d(TAG, "mp4: senc lu comme echantillon entierement chiffre (IV $stride octets)")
        val out = ArrayList<EncryptionEntry>()
        for (i in 0 until count) {
            val at = payloadStart + i.toLong() * stride
            if (at + stride > senc.end) {
                break
            }
            out.add(EncryptionEntry(segment.copyOfRange(at.toInt(), (at + stride).toInt()), 0, sizes[i]))
        }
        return out
    }
}
