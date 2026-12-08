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

import android.content.Context
import android.util.Log

/**
 * Reglages de synchro memorises sur la TV (SharedPreferences, application debuggable).
 *
 * Le decalage audio qui marche a l'oeil est propre a chaque chaine (les timelines Free n'ont
 * pas la meme origine) et a la latence de l'appareil : il est donc enregistre par chaine,
 * charge au demarrage du direct, et ajustable a la telecommande sans redemarrer la lecture.
 *
 * Aucun jeton, aucun identifiant personnel : que des reglages et un mode.
 */
object SyncStore {

    private const val TAG = "FreeTvWebView"
    private const val FILE = "freetv-sync"
    private const val KEY_OFFSET = "audiooffset."
    private const val KEY_MODE = "synchro.mode"
    private const val KEY_LAST = "derniere.numero"
    private const val KEY_FAVORITES = "favoris"
    private const val KEY_REGION = "region"
    private const val KEY_AUDIO = "audioid."
    private const val KEY_LICENCE = "licence.ok"
    private const val KEY_LICENCE_BLOQUEE = "licence.blockee"

    /** Cle par chaine (identifiant OQEE) ; `defaut` sert aux chaines hors table et au repli. */
    fun keyOf(channel: ChannelData.Channel?): String =
        if (channel != null) "c${channel.oqee}" else "defaut"

    fun offsetOf(context: Context, channel: ChannelData.Channel?): Long {
        val store = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val own = store.getLong(KEY_OFFSET + keyOf(channel), Long.MIN_VALUE)
        if (own != Long.MIN_VALUE) {
            return own
        }
        return store.getLong(KEY_OFFSET + "defaut", 0L)
    }

    fun saveOffset(context: Context, channel: ChannelData.Channel?, valueMs: Long) {
        val key = keyOf(channel)
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putLong(KEY_OFFSET + key, valueMs)
            .apply()
        Log.i(TAG, "synchro: decalage audio memorise pour $key = $valueMs ms")
    }

    /**
     * Piste audio choisie pour une chaine (id du manifeste, voir Mpd.audioRepresentations).
     * Vide = choix automatique du lecteur (piste principale en langue declaree).
     */
    fun audioIdOf(context: Context, channel: ChannelData.Channel?): String {
        val store = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val own = store.getString(KEY_AUDIO + keyOf(channel), "") ?: ""
        if (own.isNotEmpty()) {
            return own
        }
        return store.getString(KEY_AUDIO + "defaut", "") ?: ""
    }

    fun saveAudioId(context: Context, channel: ChannelData.Channel?, id: String) {
        val key = keyOf(channel)
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_AUDIO + key, id).apply()
        Log.i(TAG, "audio: piste $id memorisee pour $key")
    }

    fun modeOf(context: Context): String =
        MediaClock.modeOf(context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_MODE, MediaClock.MODE_MEDIA))

    fun saveMode(context: Context, mode: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, MediaClock.modeOf(mode))
            .apply()
        Log.i(TAG, "synchro: mode memorise ${MediaClock.modeOf(mode)}")
    }

    /** Chaine lue en dernier : le lanceur s'y pose, comme un rappel de zapping. */
    fun saveLastChannel(context: Context, channel: ChannelData.Channel?) {
        if (channel == null) {
            return
        }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_LAST, channel.number)
            .apply()
    }

    fun lastChannel(context: Context): ChannelData.Channel? {
        val number = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(KEY_LAST, -1)
        if (number < 0) {
            return null
        }
        return ChannelData.CHANNELS.firstOrNull { it.number == number }
    }

    /** Numeros mis en favori a la telecommande (Menu ou Etoile), dans l'ordre du plan de service. */
    fun favorites(context: Context): Set<Int> {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_FAVORITES, "") ?: ""
        return raw.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    fun isFavorite(context: Context, channel: ChannelData.Channel?): Boolean =
        channel != null && channel.number in favorites(context)

    /** Bascule un favori et rend l'etat nouveau : le lanceur reconstruit sa grille avec. */
    fun toggleFavorite(context: Context, channel: ChannelData.Channel?): Boolean {
        if (channel == null) {
            return false
        }
        val kept = favorites(context).toMutableSet()
        val added = if (!kept.remove(channel.number)) {
            kept.add(channel.number)
            true
        } else {
            false
        }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_FAVORITES, kept.sorted().joinToString(",")).apply()
        Log.i(TAG, "interface: favori ${if (added) "ajoute" else "retire"} pour la chaine ${channel.number}")
        return added
    }

    /**
     * Numeros dont la licence Widevine a ete accordee au moins une fois sur cette TV.
     *
     * Le plan de service publie `free_access: false` sur 398 des 690 numeros embarques et
     * l'application Free affiche un cadenas la-dessus (champ `freeAccess`, `LockCorner`). Mais ce
     * drapeau ne dit pas ce que CE compte peut lire, mesure du 07/12 sur la BRAVIA : Love Nature
     * (555) est marque payant et joue sans difficulte, OCS (162) recoit `need_subscription`.
     * Le lanceur lve donc le cadenas des qu'une lecture a ete acceptee, et le remet ailleurs.
     */
    fun licenceOk(context: Context): Set<Int> {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_LICENCE, "") ?: ""
        return raw.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    /** Enregistre une licence accordee : le cadenas annonce a tort par le plan disparait. */
    fun rememberLicence(context: Context, channel: ChannelData.Channel?) {
        if (channel == null) {
            return
        }
        if (channel.canalplus) {
            // Une cle recue pour un flux CANAL+ ne s'ecrit pas : `ChannelAccess.canalNonLisible`
            // ne regarde volontairement que la preuve de la session (une fenetre de promo peut
            // rouvrir la chaine, la puce tombe d'elle-meme). Ecrire ici ne servirait a rien et
            // remettrait dans la preference des numeros qui n'y ont rien a faire.
            return
        }
        val number = channel.number
        val editor = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
        var annonce = false
        if (number !in licenceOk(context)) {
            editor.putString(KEY_LICENCE, (licenceOk(context) + number).sorted().joinToString(","))
            annonce = true
        }
        if (number in licenceBloquee(context)) {
            editor.putString(KEY_LICENCE_BLOQUEE,
                (licenceBloquee(context) - number).sorted().joinToString(","))
            annonce = true
        }
        if (!annonce) {
            return
        }
        editor.apply()
        Log.i(TAG, "acces: licence accordee au moins une fois pour la chaine $number")
    }

    /**
     * Numeros dont Free a refuse la licence (`need_subscription` mesure sur OCS 162 a 17:23,
     * 2018 octets de demande refusee en 0,1 s). C'est la seule preuve d'acces dont on dispose pour
     * CE compte : le plan de service, lui, annonce `free_access: false` sur 398 numeros dont des
     * chaines qui marchent tres bien (Love Nature 555) et des chaines sans cadenas chez Free
     * (Eurosport 1 au 35, signale par l'utilisateur le 07/12). Le cadenas n'est donc pose qu'apres
     * refus, et il disparait des qu'une lecture est acceptee.
     */
    fun licenceBloquee(context: Context): Set<Int> {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_LICENCE_BLOQUEE, "") ?: ""
        return raw.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    /**
     * Enregistre un refus de licence : le lanceur posera desormais un cadenas sur la carte.
     *
     * Le dernier etat gagne, dans les deux sens (mesure 07/12 : `licence.blockee = 162,808,809`
     * alors que `licence.ok` contenait aussi 809 — la 809 avait ete lue puis refusee). Sans cela,
     * un nettoyage de `licence.blockee` ferait disparaitre un cadenas merite : ce sont les deux
     * faces d'un meme etat, pas deux souvenirs independants.
     */
    fun rememberLicenceBloquee(context: Context, channel: ChannelData.Channel?) {
        if (channel == null) {
            return
        }
        val number = channel.number
        val editor = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
        var annonce = false
        if (number !in licenceBloquee(context)) {
            editor.putString(KEY_LICENCE_BLOQUEE,
                (licenceBloquee(context) + number).sorted().joinToString(","))
            annonce = true
        }
        if (number in licenceOk(context)) {
            editor.putString(KEY_LICENCE, (licenceOk(context) - number).sorted().joinToString(","))
            Log.i(TAG, "acces: la chaine $number passait pour « licence accordee » : " +
                "le refus recent la remplace")
            annonce = true
        }
        if (!annonce) {
            return
        }
        editor.apply()
        Log.i(TAG, "acces: licence refusee par Free pour la chaine $number")
    }

    /**
     * Menage dans `licence.ok` : les numeros `from_canalplus` en sortent. Ils n'y ont jamais leur
     * place (voir `rememberLicence`), et ils s'y sont trouves a cause d'un bug aujourd'hui corrige
     * : jusqu'en 1.6.2, le cycle de lecture enregistrait sa cle APRES sa fin, sur la chaine alors
     * pointee par `channel`. Mesure du 08/12 sur la BRAVIA, `licence.ok` contenait 44 et 49 — deux
     * CANAL+ que `license.oqee.net` n'a jamais licencies (banc `IA/tools/canal-banc.sh`, phase 8).
     * Ces preuves sont inertes depuis 1.6.1 (`canalNonLisible` ignore la preuve persistee), mais
     * elles font perdre du temps a chaque lecture des journaux.
     */
    fun nettoyerPreuvesCanal(context: Context): Int {
        val ok = licenceOk(context)
        val canal = ok.filter { it in ChannelData.NUMEROS_CANAL }
        if (canal.isEmpty()) {
            return 0
        }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_LICENCE, (ok - canal.toSet()).sorted().joinToString(","))
            .apply()
        Log.i(TAG, "acces: ${canal.size} preuve(s) accordee(s) retiree(s) de licence.ok " +
            "(${canal.sorted().joinToString(",")}) : flux CANAL+, jamais licencies par ce moteur")
        return canal.size
    }

    /**
     * Region choisie pour un numero regional du plan (mesure : 3 France 3, codes FR-A..FR-X).
     * Nulle quand le flux national du groupe est laisse tel quel : c'est le comportement par
     * defaut, celui du plan de service.
     */
    fun regionOf(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_REGION, "")
            ?.takeIf { it.isNotEmpty() }

    fun saveRegion(context: Context, code: String?) {
        val editor = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
        if (code == null) {
            editor.remove(KEY_REGION)
        } else {
            editor.putString(KEY_REGION, code)
        }
        editor.apply()
        Log.i(TAG, "interface: region $code retenue pour les chaines regionales")
    }

    /** Ce que le banc relit pour savoir ou en sont les reglages. */
    fun summary(context: Context): String {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val values = prefs.all.filterKeys { it.startsWith(KEY_OFFSET) }
            .entries.joinToString(", ") { (key, value) -> key.removePrefix(KEY_OFFSET) + "=" + value }
        val tracks = prefs.all.filterKeys { it.startsWith(KEY_AUDIO) && it != KEY_AUDIO + "defaut" }
            .entries.joinToString(", ") { (key, value) -> key.removePrefix(KEY_AUDIO) + "->" + value }
        val licence = (prefs.getString(KEY_LICENCE, "") ?: "").split(',')
            .mapNotNull { it.trim().toIntOrNull() }.sorted().joinToString(",")
        val bloquee = (prefs.getString(KEY_LICENCE_BLOQUEE, "") ?: "").split(',')
            .mapNotNull { it.trim().toIntOrNull() }.sorted().joinToString(",")
        return "mode=${prefs.getString(KEY_MODE, MediaClock.MODE_MEDIA)} " +
            "region=${prefs.getString(KEY_REGION, "aucune")} " +
            "licence_ok=[$licence] licence_refusee=[$bloquee] " +
            "decalages=[" + values + "] pistes_audio=[" + tracks + "]"
    }
}
