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
 * Lecteur de manifeste DASH (MPD) minimal, limite a ce que Free produit pour le direct.
 *
 * Forme rencontree (mesuree sur https://api-proxad.oqee.net/playlist/v1/live/612/1/live.mpd) :
 *   <Period><AdaptationSet contentType="video">
 *     <ContentProtection schemeIdUri="urn:uuid:edef8ba9-..."><cenc:pssh>...</cenc:pssh></ContentProtection>
 *     <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="..."/>
 *     <Representation id="381" bandwidth="1600000" codecs="avc1.64001f" mimeType="video/mp4"
 *                     width="896" height="504" frameRate="25">
 *       <SegmentTemplate timescale="90000" initialization=".../0_1_381_init" media=".../0_1_381_$Time$">
 *         <SegmentTimeline><S t="161446878693630" d="288000" r="4502"/></SegmentTimeline>
 *       </SegmentTemplate>
 *
 * Seules les pistes que l'appareil peut vraiment decoder sont retournees : les Representations
 * HEVC/AV1 sont ecartees, comme dans le script de compatibilite applique au WebView.
 * Le contenu des balises DRM (ContentProtection, PSSH) n'est pas modifie.
 */
object Mpd {

    private const val WIDEVINE_UUID = "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"

    private const val TAG = "FreeTvWebView"

    /**
     * Creneaux les plus recents gardes par `timelineOf` : la fenetre du direct que le lecteur
     * connait sans relire le manifeste. Doit rester >= au `segments` le plus grand teste en banc
     * (au-dela, `NativeDashFlow` le signale dans le journal au lieu de le taire).
     */
    const val TIMELINE_KEEP = 8

    private val BLOCKED_CODECS = listOf("hvc1", "hev1", "h265", "hevc", "av01")

    class Representation(
        val id: String,
        val codecs: String,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val bandwidth: Long,
        val frameRate: Int,
        val initUrl: String,
        val mediaTemplate: String,
        val timescale: Long,
        val segmentTimes: List<Long>,
        /** Duree d'un creneau dans l'echelle `timescale` (SegmentTemplate@duration ou premier <S d=). */
        val segmentDuration: Long,
        val kidHex: String?,
        /** Langue declaree (AdaptationSet ou Representation) : « fra », « und »... */
        val lang: String = "",
        /** Role de la piste (balise Role value=) : « main », « description »... */
        val role: String = "",
    ) {
        fun describe(): String = "id=$id $codecs ${width}x$height @${bandwidth / 1000}k images=${segmentTimes.size}"
        val isBlockedCodec: Boolean get() = BLOCKED_CODECS.any { codecs.contains(it, true) }

        /** Piste audiodescription ou commentaire : ce n'est pas la piste principale. */
        val isDescriptionTrack: Boolean
            get() = role.equals("description", true) || role.equals("commentary", true)

        /** Piste sans langue declaree (« und ») : la proposer, jamais la choisir par defaut. */
        val hasDeclaredLanguage: Boolean get() = lang.isNotEmpty() && !lang.equals("und", true)

        /** Nom court affiche a lecran quand on change de piste a la telecommande. */
        fun label(): String =
            listOf(roleLabel(), langLabel()).filter { it.isNotBlank() }.joinToString(" · ")

        private fun roleLabel(): String = when (role.lowercase()) {
            "" -> "piste $id"
            "main" -> "principale"
            "description" -> "audiodescription"
            "commentary" -> "commentaire"
            "supplementary" -> "annexe"
            else -> role
        }

        private fun langLabel(): String = when (lang.lowercase()) {
            "" -> ""
            "und", "mis", "mul" -> "sans langue"
            "fra", "fre", "fr" -> "français"
            "eng", "en", "gba" -> "anglais"
            else -> lang
        }

        fun segmentUrl(time: Long): String =
            mediaTemplate.replace("\$Time\$", time.toString()).replace("\$RepresentationID\$", id)
    }

    /**
     * Pistes video declarees par le dernier manifeste lu, codecs non lisibles compris (HEVC, AV1).
     * Le lecteur s'en sert pour expliquer a l'ecran pourquoi il n'a rien a decoder : le 776
     * Stingray Festival 4K ne publie que du `hvc1.2.4.L153.90` en 3840x2160 (mesure du 07/12).
     */
    @Volatile var lastVideoDeclared: List<Representation> = emptyList()
        private set

    /** Représentations vidéo H.264 disponibles, triees de la plus haute a la plus basse qualite. */
    fun videoRepresentations(xml: String): List<Representation> {
        val out = ArrayList<Representation>()
        var searchFrom = 0
        while (true) {
            val start = xml.indexOf("<AdaptationSet", searchFrom)
            if (start < 0) {
                break
            }
            val end = xml.indexOf("</AdaptationSet>", start)
            if (end < 0) {
                break
            }
            val block = xml.substring(start, end)
            out.addAll(parseAdaptationSet(block, audio = false))
            searchFrom = end + 16
        }
        lastVideoDeclared = out.toList()
        val video = out.filter { !it.isBlockedCodec && it.initUrl.isNotEmpty() && it.mediaTemplate.isNotEmpty() }
        Log.i(TAG, "mpd: ${out.size} representation(s) video declarees, ${video.size} retainues " +
            "(ecartees : ${out.size - video.size})")
        for (rep in video) {
            Log.i(TAG, "mpd: ${rep.describe()} kid=${rep.kidHex ?: "-"}")
        }
        return video.sortedByDescending { it.bandwidth }
    }

    /**
     * Representations audio (AAC) declarees par le manifeste, de la plus haute a la plus basse.
     * Les codecs que l'appareil ne connait pas (e-ac3, ac-4) sont ecartes et journalises.
     */
    fun audioRepresentations(xml: String): List<Representation> {
        val found = ArrayList<Representation>()
        var searchFrom = 0
        while (true) {
            val start = xml.indexOf("<AdaptationSet", searchFrom)
            if (start < 0) {
                break
            }
            val end = xml.indexOf("</AdaptationSet>", start)
            if (end < 0) {
                break
            }
            found.addAll(parseAdaptationSet(xml.substring(start, end), audio = true))
            searchFrom = end + 16
        }
        val audio = found.filter {
            (it.codecs.startsWith("mp4a") || it.mimeType.contains("mp4a")) &&
                it.initUrl.isNotEmpty() && it.mediaTemplate.isNotEmpty()
        }
        Log.i(TAG, "mpd: ${found.size} representation(s) audio declarees, ${audio.size} exploitables " +
            "(ecartees : ${found.size - audio.size})")
        for (rep in audio) {
            Log.i(TAG, "mpd: audio ${rep.describe()} ${rep.label()} kid=${rep.kidHex ?: "-"}")
        }
        return audio.sortedByDescending { it.bandwidth }
    }

    /**
     * Pistes de sous-titres declarees (mesure : ids 455 « caption » et 461 « subtitle », codecs
     * stpp = TTML encapsule dans un fragment MP4). Elles ne portent AUCUN ContentProtection :
     * le texte est clair, donc lisible sans licence.
     */
    fun textRepresentations(xml: String): List<Representation> {
        val found = ArrayList<Representation>()
        var searchFrom = 0
        while (true) {
            val start = xml.indexOf("<AdaptationSet", searchFrom)
            if (start < 0) {
                break
            }
            val end = xml.indexOf("</AdaptationSet>", start)
            if (end < 0) {
                break
            }
            found.addAll(parseAdaptationSet(xml.substring(start, end), audio = false, text = true))
            searchFrom = end + 16
        }
        val text = found.filter { it.codecs.isNotEmpty() && it.initUrl.isNotEmpty() && it.mediaTemplate.isNotEmpty() }
        for (rep in text) {
            Log.i(TAG, "mpd: sous-titres ${rep.describe()} ${rep.label()} chiffre=" +
                (if (rep.kidHex == null) "non" else "oui"))
        }
        return text
    }

    private fun parseAdaptationSet(block: String, audio: Boolean, text: Boolean = false): List<Representation> {
        val contentType = attr(block, "contentType").orEmpty()
        val mimeType = attr(block, "mimeType").orEmpty()
        val isAudio = contentType.contains("audio") || mimeType.contains("audio")
        val isText = contentType.contains("text") || mimeType.contains("ttml") || mimeType.contains("text/")
        // Un AdaptationSet n'est classe que dans une categorie : sans ce controle, les pistes de
        // sous-titres (contentType="text") se retrouvaient melees aux pistes video.
        val wanted = if (text) isText else if (audio) isAudio else !isAudio && !isText
        if (!wanted) {
            return emptyList()
        }
        val setId = attr(block, "cenc:default_KID")
        val setLang = attr(block, "lang").orEmpty()
        val setRole = roleValueOf(block).orEmpty()
        val setTemplate = attr(block, "initialization")
        val setMedia = attr(block, "media")
        val setTimescale = attr(block, "timescale")?.toLongOrNull() ?: 90_000L
        val setTimeline = timelineOf(block)

        val out = ArrayList<Representation>()
        var searchFrom = 0
        while (true) {
            val start = block.indexOf("<Representation", searchFrom)
            if (start < 0) {
                break
            }
            val head = block.substring(start, block.indexOf('>', start).coerceAtLeast(start))
            val repEnd = block.indexOf("</Representation>", start)
            val repBlock = if (repEnd < 0) block.substring(start) else block.substring(start, repEnd)

            val init = attr(repBlock, "initialization") ?: setTemplate
            val media = attr(repBlock, "media") ?: setMedia
            val timescale = attr(repBlock, "timescale")?.toLongOrNull() ?: setTimescale
            val timeline = timelineOf(repBlock).ifEmpty { setTimeline }

            out.add(
                Representation(
                    id = attr(repBlock, "id") ?: "",
                    codecs = attr(repBlock, "codecs") ?: "",
                    mimeType = attr(repBlock, "mimeType") ?: mimeType,
                    width = attr(repBlock, "width")?.toIntOrNull() ?: 0,
                    height = attr(repBlock, "height")?.toIntOrNull() ?: 0,
                    bandwidth = attr(repBlock, "bandwidth")?.toLongOrNull() ?: 0L,
                    frameRate = frameRateOf(repBlock),
                    initUrl = init.orEmpty(),
                    mediaTemplate = media.orEmpty(),
                    timescale = timescale,
                    segmentTimes = timeline,
                    segmentDuration = durationOf(repBlock).takeIf { it > 0 } ?: durationOf(block),
                    kidHex = attr(repBlock, "cenc:default_KID") ?: setId,
                    lang = attr(repBlock, "lang") ?: setLang,
                    role = roleValueOf(repBlock) ?: setRole,
                )
            )
            searchFrom = if (repEnd < 0) block.length else repEnd + 17
            if (head.isEmpty()) {
                break
            }
        }
        return out
    }

    /**
     * Duree d'un creneau, dans l'echelle de temps de la piste : SegmentTemplate@duration, sinon le
     * premier <S d=> du SegmentTimeline. Sert a combler les durees que le fragment ne declare pas.
     */
    private fun durationOf(block: String): Long {
        Regex("<SegmentTemplate\\b([^>]*)>").find(block)?.let { template ->
            val declared = Regex("""duration\s*=\s*"(\d+)""").find(template.groupValues[1])
                ?.groupValues?.get(1)?.toLongOrNull()
            if (declared != null && declared > 0) {
                return declared
            }
        }
        return Regex("<S\\b([^>]*)/?>").findAll(block).mapNotNull {
            Regex("""d\s*=\s*"(\d+)""").find(it.groupValues[1])?.groupValues?.get(1)?.toLongOrNull()
        }.firstOrNull() ?: 0L
    }

    /**
     * Temps de segments (SegmentTimeline) : developpe les repetitions <S t= d= r=>.
     * Seuls les `TIMELINE_KEEP` plus recents sont gardes : ce sont les creneaux exploitables du
     * direct, les plus anciens ne seraient plus jamais joues.
     */
    private fun timelineOf(block: String): List<Long> {
        val times = ArrayList<Long>()
        var previousEnd: Long? = null
        for (match in Regex("<S\\b([^>]*)/?>").findAll(block)) {
            val attributes = match.groupValues[1]
            val t = Regex("""t\s*=\s*"(\d+)"""").find(attributes)?.groupValues?.get(1)?.toLongOrNull()
            val d = Regex("""d\s*=\s*"(\d+)"""").find(attributes)?.groupValues?.get(1)?.toLongOrNull()
            val r = Regex("""r\s*=\s*"(-?\d+)"""").find(attributes)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (d == null || d <= 0) {
                continue
            }
            var time = t ?: previousEnd ?: 0L
            var remaining = r.coerceAtLeast(0)
            while (remaining < 100_000) {
                times += time
                if (times.size > 20_000) {
                    break
                }
                time += d
                if (remaining == 0) {
                    break
                }
                remaining--
            }
            previousEnd = time
        }
        return if (times.size <= TIMELINE_KEEP) times
            else times.subList(times.size - TIMELINE_KEEP, times.size)
    }

    private fun frameRateOf(block: String): Int {
        val raw = attr(block, "frameRate") ?: return 0
        return try {
            if (raw.contains('/')) {
                val parts = raw.split('/')
                (parts[0].toLong() / parts[1].toLong()).toInt()
            } else {
                raw.toLong().toInt()
            }
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * Role d'une piste : la balise Role (schemeIdUri urn:mpeg:dash:role:2011) est portee par
     * l'AdaptationSet chez Free (mesure TF1 : 376 main/fra, 377 main/und, 463 description/fra).
     */
    private fun roleValueOf(block: String): String? {
        val tag = Regex("<Role\\b([^>]*)/?>").find(block) ?: return null
        return Regex("value\\s*=\\s*\"([^\"]+)\"").find(tag.groupValues[1])?.groupValues?.get(1)
    }

    private fun attr(block: String, name: String): String? {
        val value = Regex("""[\s"]${Regex.escape(name)}\s*=\s*"([^"]*)"""").find(block)
        return value?.groupValues?.get(1)
    }

    /**
     * PSSH Widevine declare dans le manifeste (<cenc:pssh> d'un ContentProtection
     * urn:uuid:edef8ba9-...). C'est l'init data que Kodi donne a MediaDrm.getKeyRequest
     * (git/xbmc/xbmc/platform/android/media/drm/MediaDrmCryptoSession.cpp:GetKeyRequest) ;
     * le navigateur fait pareil (Shaka transmet le PSSH au CDM).
     * Le contenu de la balise n'est pas modifie, seulement decode (base64 -> octets).
     */
    fun widevinePssh(xml: String): ByteArray? {
        // Methode directe : on cherche la balise <cenc:pssh> puis on remonte a la balise
        // ContentProtection qui la porte (le PSSH n'existe qu'a l'interieur de celle-ci).
        var attempts = 0
        for (pssh in Regex("<cenc:pssh[^>]*>(.*?)</cenc:pssh>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            attempts++
            val opener = xml.lastIndexOf("<ContentProtection", pssh.range.first)
            if (opener < 0) {
                continue
            }
            val tag = xml.substring(opener, minOf(xml.length, pssh.range.first))
            if (!tag.contains(WIDEVINE_UUID, true)) {
                continue
            }
            val encoded = pssh.groupValues[1].filterNot { it.isWhitespace() }
            if (encoded.isEmpty()) {
                continue
            }
            val bytes = try {
                android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            } catch (_: Throwable) {
                continue
            }
            val header = bytes.take(4).joinToString("") { "%02x".format(it) }
            Log.i(TAG, "mpd: PSSH Widevine ${bytes.size} octets (boite $header, " +
                "KID declares " + kidsOf(bytes).size + ", pssh testes $attempts)")
            return bytes
        }
        val mentions = Regex("ContentProtection").findAll(xml).count()
        val around = diagnosticAround(xml, "cenc:pssh")
        Log.w(TAG, "mpd: aucun PSSH Widevine exploitable (pssh testes $attempts, " +
            "mentions ContentProtection=$mentions, texte ${xml.length} o) $around")
        return null
    }

    /** Fragment du manifeste autour d'un marqueur, pour diagnostic (borné, sans jeton). */
    private fun diagnosticAround(xml: String, marker: String): String {
        val index = xml.indexOf(marker)
        if (index < 0) {
            return "(marqueur $marker absent)"
        }
        val from = maxOf(0, index - 90)
        val to = minOf(xml.length, index + 90)
        return ("autour de $marker: " + xml.substring(from, to))
            .replace(9.toChar(), 32.toChar()).replace(10.toChar(), 32.toChar())
            .replace(13.toChar(), 32.toChar())
    }

    /** Tous les KID declares par le manifeste (video + audio), sans tirets. */
    fun allKids(xml: String): List<String> =
        Regex("""cenc:default_KID\s*=\s*"([0-9a-fA-F-]+)"""").findAll(xml)
            .map { it.groupValues[1].replace("-", "").lowercase() }
            .distinct()
            .toList()

    /**
     * KID declares dans une boite PSSH (en-tete ISO BMFF, UUID Widevine, puis compteur de
     * followed-by key IDs sur 16 octets). Lecture seule, pour le diagnostic.
     */
    private fun kidsOf(pssh: ByteArray): List<String> {
        val systemId = WIDEVINE_UUID.replace("-", "")
        val needle = ByteArray(16) { systemId.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val out = ArrayList<String>()
        var position = 0
        while (position + 20 <= pssh.size) {
            if (pssh.copyOfRange(position, position + 16).contentEquals(needle)) {
                val count = ((pssh[position + 16].toInt() and 0xff) shl 24) or
                    ((pssh[position + 17].toInt() and 0xff) shl 16) or
                    ((pssh[position + 18].toInt() and 0xff) shl 8) or
                    (pssh[position + 19].toInt() and 0xff)
                var cursor = position + 20
                var remaining = count.coerceAtMost(16)
                while (remaining > 0 && cursor + 16 <= pssh.size) {
                    out.add(pssh.copyOfRange(cursor, cursor + 16).joinToString("") { "%02x".format(it) })
                    cursor += 16
                    remaining--
                }
                break
            }
            position++
        }
        return out
    }

    /** Choix de la meilleure representation H.264 qui tient dans la surface (720p max). */
    fun pickVideo(representations: List<Representation>, surfaceHeight: Int): Representation? =
        representations.filter { it.height in 1..maxOf(surfaceHeight, 360) }
            .maxByOrNull { it.bandwidth }
}
