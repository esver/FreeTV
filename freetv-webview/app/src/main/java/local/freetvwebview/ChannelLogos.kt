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
import android.view.View
import android.widget.ImageView

/**
 * Logos officiels des chaines, embarques dans l'application.
 *
 * Les images sont celles que Free affiche lui-meme : `icon_dark` du plan de service
 * (api/v7/service_plan), telechargees en 128 px par IA/tools/logos-tv.py dans
 * res/drawable-nodpi/chain_<numero>.png. Rien n'est dessine ni recolle : c'est l'identite
 * visuelle de l'application d'origine.
 *
 * Les identifiants de ressource sont recherche une fois puis garde en memoire : un ecran de
 * 47 chaines ne doit pas payer getIdentifier a chaque defilement.
 */
object ChannelLogos {

    private val cache = HashMap<Int, Int>()

    /** Identifiant de ressource, 0 quand le logo n'a pas ete embarque pour cette chaine. */
    fun resOf(context: Context, channel: ChannelData.Channel?): Int {
        val number = channel?.number ?: return 0
        cache[number]?.let { return it }
        val id = context.resources.getIdentifier("chain_$number", "drawable", context.packageName)
        cache[number] = id
        return id
    }

    /** Applique le logo (ou masque la case quand il manque : la carte reste lisible). */
    fun apply(context: Context, view: ImageView, channel: ChannelData.Channel?) {
        val id = resOf(context, channel)
        if (id == 0) {
            view.setImageDrawable(null)
            view.visibility = View.INVISIBLE
            return
        }
        view.setImageResource(id)
        view.visibility = View.VISIBLE
    }

    /** Combien de logos sont reellement presents (affiche dans le journal du banc). */
    fun count(context: Context): Int =
        ChannelData.CHANNELS.count { resOf(context, it) != 0 }
}
