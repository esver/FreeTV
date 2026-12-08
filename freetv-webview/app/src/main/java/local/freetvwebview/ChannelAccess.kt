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
 * Une chaine est-elle fermee, et surtout est-elle LISIBLE par ce moteur ? Regle unique, partagee
 * par la grille (le cadenas s'y dessine, 1.5.9) et par le zapping (Prog +/- saute ce qui n'est pas
 * regardable, demande du 07/12).
 *
 * Cadenas, dans l'ordre de confiance (mesure du 07/12) :
 *  1. preuve de licence refusee (`need_subscription` mesure sur OCS 162) : cadenas ;
 *  2. preuve de licence accordee au moins une fois sur ce compte : pas de cadenas ;
 *  3. a defaut, la regle de Free elle-meme (`AccountRights.isLocked`, copie de `ep=sf??dr.free_access`
 *     + `bf=!(ep||ln(...))` du bundle) avec les droits du compte lus sur `api/v3/user/rights_proxad`.
 *
 * Le seul drapeau `payant` du plan ne suffisait pas : Eurosport 1 (35) est marque
 * `free_access: false` alors que la page tv.free.fr n'y met aucun cadenas — le compte le tient par
 * le pack offert « Famille by Canal + Eurosport 1 ». Inversement Love Nature (555) est marque payant
 * et joue. Les droits du compte sont la piece qui manquait.
 *
 * Deuxieme categorie, decouverte le 07/12 a 23:52 (journal `IA/logs/tv-44-licence-refusee-2352.log`) :
 * les chaines que le plan marque `from_canalplus` — 44 a 49 sur la BRAVIA, et les memes flux aux
 * numeros 157-160, 242, 380 — ne sont pas licenciees par `license.oqee.net`. Les six repondent
 * toutes, en ~0,5 s, `HTTP 200` avec un corps de 0 octet et `error.code = "invalid_request"`
 * (« bad request 2 »), pendant que 35 Eurosport 1 et 50 Disney Channel recoivent `PlayAllowed=True`.
 * Le bundle web ne passe pas non plus par la licence Free pour elles : pour une chaine
 * `from_canalplus` il monte un lecteur CANAL+ dans une iframe (`contentWindow.postMessage`,
 * `canalplus_id` approche de `auth.tvRights.payload.canal_rights.channels`, jeton `ia(ifc + sel)`)
 * : un lecteur que ce projet ne reimplemente pas, et un droit CANAL+ que `rights.packs` et
 * `rights.channels` ne disent pas (`AccountRights.canalAbonne`).
 *
 * Ce ne sont donc PAS des cadenas — Free ne les ferme pas, leur `free_access` est le defaut `true`
 * du plan — mais des flux qu'aucun de nos decodeurs ne sait ouvrir. D'ou l'incoherence vue a
 * l'ecran le 07/12 : aucune marque sur la carte de la 44, et une licence refusee en la zappant.
 * Elles sont desormais signalees a part (puce « CANAL+ ») et sautees par Prog +/-. De la 35,
 * Prog + mene a la 50 Disney Channel et non a la 44 (attendu de l'utilisateur, et ce que la
 * licence confirme), avec 9 chaines ecartees en route : 36-39 (beIN, Ligue 1+, cadenas) et 44-49.
 */
object ChannelAccess {

    private const val TAG = "FreeTvWebView"

    /**
     * Numeros dont une licence a ete accordee PENDANT CETTE SESSION du lecteur. Pour une chaine
     * CANAL+, c'est la seule preuve qui compte : la preuve persistee (`SyncStore.licenceOk`) a fait
     * son temps — la 44 et la 49 y figuraient, et Free les refuse systematiquement (mesure du
     * 07/12 23:52) : ces entrees venaient de la course corrigee en 1.6.2-preuve et sont nettoyees
     * par `SyncStore.nettoyerPreuvesCanal`. Pour le cadenas ordinaire, la preuve persistee garde
     * son droit.
     */
    @Volatile private var accordeeSession = emptySet<Int>()

    /** Le lecteur vient d'obtenir une cle pour cette chaine : preuve fraiche, en memoire seule. */
    fun markAccordee(channel: ChannelData.Channel?) {
        val number = channel?.number ?: return
        if (number in accordeeSession) {
            return
        }
        accordeeSession = accordeeSession + number
        if (channel.canalplus) {
            Log.i(TAG, "acces: ${channel.number} ${channel.name} (chaine CANAL+ du plan) a recu une " +
                "licence pendant cette session : elle n'est plus sautee par le zapping")
        }
    }

    /** Cadenas avec les souvenirs deja en main : le lanceur les cache pour dessiner la grille. */
    fun locked(
        channel: ChannelData.Channel,
        bloquee: Set<Int>,
        accordee: Set<Int>
    ): Boolean = when {
        channel.number in bloquee -> true
        channel.number in accordee -> false
        else -> AccountRights.isLocked(channel)
    }

    /**
     * Cadenas relu a chaque fois : le lecteur ne cache rien, et la licence qui vient de tomber
     * pour une chaine est une preuve fraiche (SyncStore.licenceOk / licenceBloquee).
     */
    fun locked(context: Context, channel: ChannelData.Channel): Boolean =
        locked(channel, SyncStore.licenceBloquee(context), SyncStore.licenceOk(context))

    /**
     * Flux CANAL+ hors de portee : le plan le marque `from_canalplus` et aucune licence ne lui a
     * ete accordee pendant cette session. Le droit CANAL+ du compte n'y change rien — meme abonne,
     * Free ouvre ces chaines dans son lecteur CANAL+ et non par `license.oqee.net`. Un compte
     * `canalAbonne` le lit donc sur sa chaine CANAL+ officielle, pas ici.
     */
    fun canalNonLisible(channel: ChannelData.Channel): Boolean =
        marqueDuPlan(channel) && channel.number !in accordeeSession

    /**
     * Le plan fait foi quand il a ete relu (il peut bouger entre deux sessions : Free peut reprendre
     * la licence de ces chaines) ; a defaut, le drapeau embarque `canalplus` suffit — verifie identique
     * au plan du 07/12 sur les 690 numeros embarques (`IA/tools/grille-audit.py`).
     */
    private fun marqueDuPlan(channel: ChannelData.Channel): Boolean =
        if (ServicePlan.lu) ServicePlan.canalPlus(channel.oqee) else channel.canalplus

    /** Ce que le zapping doit ecarter : cadenas ferme OU flux CANAL+ que ce moteur ne sait pas lire. */
    fun nonLisible(
        channel: ChannelData.Channel,
        bloquee: Set<Int>,
        accordee: Set<Int>
    ): Boolean = locked(channel, bloquee, accordee) || canalNonLisible(channel)

    /** Meme reponse, en relisant les souvenirs (le lecteur ne les cache pas). */
    fun nonLisible(context: Context, channel: ChannelData.Channel): Boolean =
        locked(context, channel) || canalNonLisible(channel)

    /**
     * Motif a l'ecran quand une chaine CANAL+ est quand meme demandee (numero tape, favori, OK sur
     * la carte) : la tentative reste ouverte — une fenetre de promo peut la rouvrir — mais Free
     * pretexte une raison de refus au lieu du mur « licence invalide » du 07/12.
     */
    fun motifCanal(channel: ChannelData.Channel): String {
        Log.i(TAG, "acces: ${channel.number} ${channel.name} est une chaine CANAL+ du plan " +
            "(drapeau from_canalplus de service_plan) : license.oqee.net repond " +
            "invalid_request (mesure 07/12 23:52), tv.free.fr la lit dans un lecteur CANAL+ separe ; " +
            "droit CANAL+ du compte = " + AccountRights.canalAbonne)
        // L'ecran doit rester court (le bandeau du lecteur est deja surcharge) : le detail — droit
        // CANAL+ du compte vu ou non — reste dans la ligne de journal ci-dessus.
        return "CANAL+ : la chaine ${channel.number} n'est pas licenciee par Free ici " +
            "(lecteur CANAL+ separe)"
    }
}
