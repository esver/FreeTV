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
import java.text.Normalizer

/**
 * Resolution du reglage `channel` du lecteur, sans appel reseau (table embarquee ChannelData).
 *
 * Trois ecritures sont acceptees :
 *  - un nom de chaine : `--es channel m6`, `--es channel "france 2"` ;
 *  - un numero de chaine : `--es channel 6` (numeros <= 90, ceux de la TNT) ;
 *  - l'identifiant du manifeste tel quel : `--es channel 612` — comportement deja verifie sur la TV.
 *
 * La table embarquee vient de l'API publique `api/v7/service_plan` que la page tv.free.fr utilise
 * deja (generee par IA/tools/chaine-map.py) : numeros, noms et identifiants publics, aucun
 * jeton ni donnee personnelle.
 */
object ChannelMap {

    private const val TAG = "FreeTvWebView"

    /** "La Chaîne L'Equipe" -> "lachainelequipe" : comparaison tolerante aux accents et ponctuations. */
    fun normalize(value: String): String {
        val flat = Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return flat.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    /**
     * Index « premier gagne ». CHANNELS est triee par numero croissant, donc un flux annonce a
     * deux numeros du plan (mesure : AB1 au 52 et au 136, Stingray Festival 4K au 776 et au 1993)
     * se resout vers le plus petit numero, et le nom d'une chaine double designe la meme chaine.
     * `associateBy` gardait le dernier : avec 690 numeros embarques, ces collisions existent.
     */
    private fun index(keyOf: (ChannelData.Channel) -> String): Map<String, ChannelData.Channel> {
        val out = HashMap<String, ChannelData.Channel>()
        for (channel in ChannelData.CHANNELS) {
            if (!out.containsKey(keyOf(channel))) {
                out[keyOf(channel)] = channel
            }
        }
        return out
    }

    private val byName: Map<String, ChannelData.Channel> by lazy { index { normalize(it.name) } }

    private val byDirect: Map<String, ChannelData.Channel> by lazy { index { it.direct } }

    private val byNumber: Map<Int, ChannelData.Channel> by lazy {
        ChannelData.CHANNELS.associateBy { it.number }
    }

    /**
     * Variantes regionales connues par identifiant de manifeste : le lanceur passe le `direct`
     * de la region retenue (mesure : 286 pour France 3 Bretagne) et le lecteur doit quand meme
     * savoir quelle chaine il lit (barre d'information, EPG, reglage audio memorise par chaine).
     */
    private val byRegionDirect: Map<String, ChannelData.Channel> by lazy {
        ChannelData.REGIONS.mapNotNull { region ->
            ChannelData.CHANNELS.firstOrNull { it.number == region.number }?.let { group ->
                ChannelData.Channel(region.number, labelOf(group, region), region.direct,
                    region.oqee, group.category, group.color, group.payant, group.adulte,
                    group.canalplus)
            }
        }.associateBy { it.direct }
    }

    /** Nul quand rien ne correspond : l'appelant garde alors la valeur telle quelle. */
    fun resolve(requested: String): ChannelData.Channel? {
        val value = requested.trim()
        if (value.isEmpty()) {
            return null
        }
        if (value.startsWith("#")) {
            return value.drop(1).toIntOrNull()?.let { byNumber[it] }
        }
        byName[normalize(value)]?.let { return it }
        byDirect[value]?.let { return it }
        byRegionDirect[value]?.let { return it }
        ChannelData.REGIONS.firstOrNull { normalize(it.name) == normalize(value) }?.let { region ->
            return byRegionDirect[region.direct]
        }
        value.toIntOrNull()?.let { number -> byNumber[number]?.let { return it } }
        return null
    }

    /**
     * Chaines dont le numero commence par les chiffres tapes, dans l'ordre des numeros :
     * c'est ce qu'un zapping a la telecommande doit proposer (« 1 » -> 1, 10, 11, 12...).
     */
    fun typedMatches(channels: List<ChannelData.Channel>, digits: String): List<ChannelData.Channel> {
        if (digits.isEmpty()) {
            return emptyList()
        }
        return channels.sortedBy { it.number }.filter { it.number.toString().startsWith(digits) }
    }

    /** Un zapping : la chaine retenue et le nombre de chaines ecartees en route. */
    class Zap(val target: ChannelData.Channel, val sautees: Int)

    /** Chaine suivante ou precedente dans l'ordre des numeros (le zapping du lecteur). */
    fun nextOf(channels: List<ChannelData.Channel>, current: ChannelData.Channel?, delta: Int):
        ChannelData.Channel? = zapOf(channels, current, delta, { false })?.target

    /**
     * Zapping dans l'ordre des numeros, en s'arretant sur la premiere chaine que `skip` laisse
     * passer. Le lanceur et le lecteur y mettent les chaines a cadenas ferme (demande du 07/12 :
     * Prog + doit amener a la chaine suivante qu'on peut vraiment regarder, pas a un mur).
     * Un tour complet sans rien d'ouvert retombe sur le voisin immediat : la touche ne doit
     * jamais rester sans effet, meme dans un onglet entierement ferme.
     */
    fun zapOf(
        channels: List<ChannelData.Channel>,
        current: ChannelData.Channel?,
        delta: Int,
        skip: (ChannelData.Channel) -> Boolean
    ): Zap? {
        val ordered = channels.sortedBy { it.number }
        if (ordered.isEmpty()) {
            return null
        }
        val size = ordered.size
        val position = current?.let { target ->
            ordered.indexOfFirst { it.number == target.number }
        } ?: -1
        var next = when {
            position < 0 -> if (delta > 0) 0 else size - 1
            else -> ((position + delta) % size + size) % size
        }
        var sautees = 0
        while (skip(ordered[next]) && sautees < size - 1) {
            next = ((next + delta) % size + size) % size
            sautees++
        }
        return Zap(ordered[next], sautees)
    }

    /** Groupe du plan pour un numero : une chaine regionale retrouve ainsi l'identifiant EPG du groupe. */
    fun groupOf(number: Int): ChannelData.Channel? = byNumber[number]

    /**
     * Regions rattachees a un numero du plan (mesure : le numero 3 est une entree
     * `regional_channel`, 24 chaines France 3 regionales) : vides pour une chaine ordinaire.
     */
    fun regionsOf(number: Int): List<ChannelData.Region> =
        ChannelData.REGIONS.filter { it.number == number }

    /** Region retenue par l'utilisateur ; nulle = flux national du groupe regional. */
    fun chosenRegion(context: Context): ChannelData.Region? =
        SyncStore.regionOf(context)?.let { code -> ChannelData.REGIONS.firstOrNull { it.code == code } }

    /** Libelle a l'ecran : « France 3 · Bretagne » (le plan nomme la chaine « France 3 Bretagne »). */
    fun labelOf(group: ChannelData.Channel, region: ChannelData.Region): String =
        group.name + " · " + region.name.removePrefix(group.name).trim().ifEmpty { region.code }

    /**
     * La chaine telle qu'elle doit etre lue : un groupe regional pointe sur la region choisie,
     * en gardant son numero, sa categorie et sa couleur. Le numero 3 reste donc le numero 3 du
     * zapping et des numeros tapes, quel que soit le reglage.
     */
    fun withRegion(context: Context, channel: ChannelData.Channel?): ChannelData.Channel? {
        val target = channel ?: return null
        val region = chosenRegion(context) ?: return target
        if (region.number != target.number) {
            return target
        }
        // Les drapeaux d'acces du groupe suivent le flux regional : sans eux une region heriterait
        // de la table par defaut (faux) et le zapping ne sauterait plus ce qu'il doit sauter.
        return ChannelData.Channel(target.number, labelOf(target, region), region.direct,
            region.oqee, target.category, target.color, target.payant, target.adulte,
            target.canalplus)
    }

    /** Chaines de la grille et du zapping : les groupes regionaux portent la region choisie. */
    fun listedChannels(context: Context): List<ChannelData.Channel> =
        ChannelData.CHANNELS.mapNotNull { withRegion(context, it) }.sortedBy { it.number }

    /** Identifiant de manifeste pour une chaine de la table embarquee. */
    fun manifestUrlOf(channel: ChannelData.Channel): String =
        "https://api-proxad.oqee.net/playlist/v1/live/${channel.direct}/1/live.mpd"

    /** Journalise la table embarquee : c'est ce que la touche « liste » aura a l'ecran. */
    fun logChannels() {
        Log.i(TAG, "chaines: ${ChannelData.CHANNELS.size} chaines principales embarquees " +
            "(source api/v7/service_plan, generee par IA/tools/chaine-map.py)")
        for (channel in ChannelData.CHANNELS) {
            Log.i(TAG, "chaines: ${channel.describe()}")
        }
    }
}
