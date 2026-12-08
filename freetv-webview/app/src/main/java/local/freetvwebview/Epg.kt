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
import org.json.JSONArray
import org.json.JSONObject

/**
 * Programme en cours / suivant, depuis l'EPG public deja utilise par tv.free.fr :
 *   https://api.oqee.net/api/v1/epg/by_channel/<id oqee>/<horodatage aligne sur l'heure>
 * (mesure hors TV : reponse ~8 ko, fenetre de 6 h, aucune donnee personnelle ni jeton).
 *
 *   https://api.oqee.net/api/v1/epg/all/<horodatage aligne sur l'heure>
 * (mesure hors TV : ~900 ko, 458 chaines, une fenetre d'une heure encadrant l'heure courante :
 * c'est un seul appel pour poser le programme sur toute la grille du lanceur, voir Epg.requestGrid.)
 *
 * L'interface s'en sert pour le bandeau du lecteur (titre + barre de progression), la fiche
 * de la chaine et les cartes de la grille, comme l'application Free. Un seul appel par chaine et
 * par tranche de 10 min : la BRAVIA n'a pas besoin de rafraichir plus vite, et le direct doit
 * demarrer sans attendre l'EPG (les appels partent dans un fil separe, voir Epg.request).
 *
 * Aucun nom de chaine n'est journalise avec un titre de programme : uniquement des compteurs.
 */
object Epg {

    private const val TAG = "FreeTvWebView"
    private const val TTL_MS = 600_000L

    class Program(val title: String, val startSeconds: Long, val endSeconds: Long,
                  val category: String, val hd: Boolean) {

        /** Avancement 0..1 dans l'emission (barre de progression du bandeau). */
        fun progress(nowSeconds: Long): Float {
            if (endSeconds <= startSeconds) {
                return 0f
            }
            return ((nowSeconds - startSeconds).toFloat() / (endSeconds - startSeconds).toFloat())
                .coerceIn(0f, 1f)
        }

        /** "20:12 - 20:56" (heure locale, sans seconde : c'est ce que l'ecran peut lire). */
        /** "20:56" seule : la fiche du direct affiche « ensuite à 20:56 ». */
        fun startHour(): String = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE)
            .format(java.util.Date(startSeconds * 1000L))

        fun hours(): String {
            val format = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE)
            return format.format(java.util.Date(startSeconds * 1000L)) + " - " +
                format.format(java.util.Date(endSeconds * 1000L))
        }
    }

    private val cache = HashMap<String, Pair<Long, List<Program>>>()

    /**
     * Horodatage attendu par l'API : aligne sur 6 h (mesure du 6 novembre, creneau 14:46 :
     * `invalid_request: timestamp should be aligned to 6 hours (expecting: 1793966400)`).
     * L'ancien alignement sur l'heure ne tombait juste que 4 fois sur 6 : la fiche restait vide
     * une grande partie de la journee. La fenetre rendue encadre l'heure courante
     * (1793966400 -> 13:00-19:00 demande a 14:47).
     */
    private const val SLOT_STEP_SECONDS = 6 * 3600L
    private fun slotSeconds(nowSeconds: Long): Long =
        nowSeconds - nowSeconds % SLOT_STEP_SECONDS

    /**
     * Creneaux tries, du plus recent au plus ancien (mesure sur tv.free.fr : la page demande
     * 1793944800 pendant que l'heure en cours est 1793955600, soit trois heures plus tot).
     * Le creneau courant peut repondre vide : on retient le creneau qui ENCADRE l'heure courante,
     * puis le precedent en repli.
     */
    private val SLOT_OFFSETS = listOf(0L, -SLOT_STEP_SECONDS)

    /** Rechargement complet (fil appelant) : null si l'EPG n'est pas joignable. */
    fun programs(channel: ChannelData.Channel): List<Program>? {
        val now = System.currentTimeMillis()
        val key = channel.oqee
        val cached = cache[key]
        if (cached != null && now - cached.first < TTL_MS) {
            return cached.second
        }
        var failure: String? = null
        var parsed: List<Program>? = null
        for (offset in SLOT_OFFSETS) {
            val slot = slotSeconds(now / 1000L) + offset
            val answer = NativeHttp.get("https://api.oqee.net/api/v1/epg/by_channel/${channel.oqee}/$slot")
            if (answer == null || answer.status !in 200..299) {
                failure = "creneau $slot : ${answer?.status ?: "aucune reponse"}"
                continue
            }
            val body = answer.text()
            val tried = try {
                parse(body)
            } catch (t: Throwable) {
                failure = "creneau $slot : reponse inexploitable (${t::class.java.simpleName})"
                continue
            }
            if (tried != null && tried.isNotEmpty()) {
                Log.i(TAG, "epg: creneau $slot retenu ( demande=${slotSeconds(now / 1000L)} )" +
                    if (offset == 0L) "" else " : le creneau courant etait vide")
                parsed = tried
                break
            }
            failure = "creneau $slot : ${if (tried == null) "reponse inexploitable" else "aucune entree"} " +
                "(${body.length} octets)"
        }
        if (parsed == null || parsed.isEmpty()) {
            Log.w(TAG, "epg: programmation indisponible pour la chaine ${channel.number} " +
                "($failure)")
            return cached?.second
        }
        cache[key] = Pair(now, parsed)
        Log.i(TAG, "epg: ${parsed.size} programmes charges pour la chaine ${channel.number}")
        return parsed
    }

    private fun parse(body: String): List<Program>? {
        val root = JSONObject(body)
        if (!root.optBoolean("success", false)) {
            return null
        }
        val entries = root.optJSONObject("result")?.optJSONArray("entries") ?: return null
        return programsOf(entries)
    }

    private fun programsOf(entries: JSONArray): List<Program> {
        val out = ArrayList<Program>()
        for (index in 0 until entries.length()) {
            val live = entries.optJSONObject(index)?.optJSONObject("live") ?: continue
            val title = live.optString("title")
            if (title.isEmpty()) {
                continue
            }
            out.add(Program(title, live.optLong("start"), live.optLong("end"),
                live.optString("category", ""), live.optBoolean("hd", false)))
        }
        return out.sortedBy { it.startSeconds }
    }

    /** Emission en cours (ou la prochaine dans la demi-heure), null si l'EPG est muet. */
    fun current(channel: ChannelData.Channel): Program? {
        val now = System.currentTimeMillis() / 1000L
        val list = programs(channel) ?: return null
        list.firstOrNull { it.startSeconds <= now && now < it.endSeconds }?.let { return it }
        return list.firstOrNull { it.startSeconds > now && it.startSeconds - now < 1_800L }
    }

    /** Emission suivante (dans les 2 h), null si l'EPG est muet : le « bientot » de la fiche. */
    fun upcoming(channel: ChannelData.Channel): Program? {
        val now = System.currentTimeMillis() / 1_000L
        val list = programs(channel) ?: return null
        return list.firstOrNull { it.startSeconds > now && it.startSeconds - now < 7_200L }
    }

    /** Programme en cours + suivant d'une chaine (relu sur l'EPG global deja charge). */
    class Schedule(val current: Program?, val next: Program?)

    /** L'EPG global est valable 5 min : la barre de progression est recalee sans recharger (voir gridProgress). */
    private const val ALL_TTL_MS = 300_000L
    private var allStamp = 0L
    private var allPrograms: Map<String, List<Program>>? = null

    /** Rechargement complet de la grille (fil appelant) : null si l'EPG global est injoignable. */
    private fun loadAll(): Map<String, List<Program>>? {
        val now = System.currentTimeMillis()
        allPrograms?.let { if (now - allStamp < ALL_TTL_MS) return it }
        val hour = now / 1000L / 3600L * 3600L
        var failure = "aucun creneau tente"
        for (offset in listOf(0L, -3600L)) {
            val slot = hour + offset
            val answer = NativeHttp.get("https://api.oqee.net/api/v1/epg/all/$slot")
            if (answer == null || answer.status !in 200..299) {
                failure = "creneau $slot : ${answer?.status ?: "aucune reponse"}"
                continue
            }
            val parsed = try {
                parseAll(answer.text())
            } catch (t: Throwable) {
                failure = "creneau $slot : reponse inexploitable (${t::class.java.simpleName})"
                continue
            }
            if (parsed != null && parsed.isNotEmpty()) {
                allStamp = now
                allPrograms = parsed
                Log.i(TAG, "epg: grille complete chargee (creneau $slot, ${parsed.size} chaines, " +
                    "${answer.body.size} octets)")
                return parsed
            }
            failure = "creneau $slot : aucune entree (${answer.body.size} octets)"
        }
        Log.w(TAG, "epg: grille complete indisponible ($failure)")
        return allPrograms
    }

    /** `result.entries` de /epg/all : un dictionnaire identifiant OQEE -> creneaux de la chaine. */
    private fun parseAll(body: String): Map<String, List<Program>>? {
        val entries = JSONObject(body).optJSONObject("result")?.optJSONObject("entries") ?: return null
        val out = HashMap<String, List<Program>>()
        for (channelId in entries.keys()) {
            val array = entries.optJSONArray(channelId) ?: continue
            val programs = programsOf(array)
            if (programs.isNotEmpty()) {
                out[channelId] = programs
            }
        }
        return out
    }

    /**
     * En cours + suivant d'une chaine sur l'EPG global (mesure : les regions France 3 y sont
     * chacune par leur identifiant, 347 pour Bretagne). Renvoie aussi le programme du groupe
     * quand une entree manque (mesure : 1303 L'Aktu Free est absent de l'EPG global).
     */
    fun scheduleOf(channel: ChannelData.Channel): Schedule? {
        val known = allPrograms ?: return null
        val programs = known[channel.oqee]
            ?: ChannelMap.groupOf(channel.number)?.oqee?.let { known[it] }
            ?: return null
        val now = System.currentTimeMillis() / 1000L
        return Schedule(programs.firstOrNull { it.startSeconds <= now && now < it.endSeconds },
            programs.firstOrNull { it.startSeconds > now })
    }

    /** Avancement dans l'emission en cours (0 quand rien n'est en cours) : barre de la carte. */
    fun gridProgress(channel: ChannelData.Channel): Float {
        val current = scheduleOf(channel)?.current ?: return 0f
        return current.progress(System.currentTimeMillis() / 1000L)
    }

    /** Toute la grille d'un seul appel : numeros -> en cours + suivant (fil separé, jamais bloquant). */
    fun requestGrid(channels: List<ChannelData.Channel>, onResult: (Map<Int, Schedule>) -> Unit) {
        Thread {
            loadAll()
            val schedules = HashMap<Int, Schedule>()
            for (channel in channels) {
                scheduleOf(channel)?.let { schedules[channel.number] = it }
            }
            val known = schedules.size
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                onResult(schedules)
                if (known < channels.size) {
                    Log.i(TAG, "epg: ${channels.size - known} chaines de la grille sans programme " +
                        "connu (${channels.size} demandees)")
                }
            }
        }.apply { name = "oqee-epg-grille"; isDaemon = true; start() }
    }

    /** En cours + suivante, dans un seul aller-retour (le cache evite un second appel reseau). */
    fun requestPair(channel: ChannelData.Channel, onResult: (Program?, Program?) -> Unit) {
        Thread {
            val list = programs(channel)
            val now = System.currentTimeMillis() / 1_000L
            val current = list?.firstOrNull { it.startSeconds <= now && now < it.endSeconds }
            val next = list?.firstOrNull { it.startSeconds > now && it.startSeconds - now < 7_200L }
            android.os.Handler(android.os.Looper.getMainLooper()).post { onResult(current, next) }
        }.apply { name = "oqee-epg"; isDaemon = true; start() }
    }

    /** Rechargement sans bloquer l'ecran : le resultat revient sur le fil principal. */
    fun request(channel: ChannelData.Channel, onResult: (Program?) -> Unit) {
        Thread {
            val program = current(channel)
            android.os.Handler(android.os.Looper.getMainLooper()).post { onResult(program) }
        }.apply { name = "oqee-epg"; isDaemon = true; start() }
    }
}
