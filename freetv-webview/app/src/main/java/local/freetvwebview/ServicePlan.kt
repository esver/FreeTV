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
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Le plan de service (`api/v7/service_plan`) relu a chaud : fenetres gratuites (`promos[]`),
 * packs qui contiennent un canal (`packs`) et drapeau `free_access`. C'est la seule source
 * partagee du plan : une seule lecture, trois usages (jeton de promo, cadenas, fiche).
 *
 * Le bundle de tv.free.fr (web/index-CCrbGUxu.js, releve 04/11 et relu le 07/12) donne la regle
 * exacte cote Free (fonction `getPromoToken`) :
 *  - la date et l'heure du moment sont formees A L'HEURE DE PARIS, puis comparees en chaines a
 *    `start_date`/`end_date` (AAAA-MM-JJ) et `daily_start_time`/`daily_end_time` (HH:MM:SS) ;
 *  - la premiere fenetre qui couvre l'instant donne son `token`, porte dans l'en-tete
 *    `X-Fbx-Promo-Token` de la licence et du manifeste (mesure sur le plan du 07/12 : le champ
 *    `fid` du JWT est l'identifiant du flux de direct, le meme que nos manifestes) ;
 *  - le cadenas de l'application officielle est DESSINE OUVRT quand la chaine porte des promos
 *    (`<Lock isOpen={!!channel.promos} />`) : la chaine reste payante, mais une fenetre la rend
 *    regardable. C'est ce que copie `ic_lock_open`.
 *
 * Le plan est public (mesure de IA/tools/chaine-map.py : il repond sans jeton) et les jetons sont
 * resignes a chaque lecture (JWT `exp` a environ sept jours) : ils sont donc relus a chaud, jamais
 * embarques dans l'APK, et ne quittent pas la memoire.
 *
 * Les deux autres morceaux du plan servent le cadenas (regle `ln(...)` du bundle, mesure 07/12) :
 *  - `channels(canal).free_access`, sinon `channels_default.free_access` : la chaine est en acces
 *    libre, donc jamais cadenastee ;
 *  - `packs(packId)` porte un `external_id` et la liste des canaux qu'il contient : un canal payant
 *    appartient a des packs, et le compte (voir `AccountRights`) dit lesquels il possede. Eurosport 1 (canal 150) est ainsi
 *    dans le pack 226 / external_id 136 « Famille by Canal + Eurosport 1 - offert », ce qui explique
 *    qu'il se lise sans abonnement et sans cadenas chez Free.
 */
object ServicePlan {

    private const val TAG = "FreeTvWebView"

    private const val ENDPOINT = "https://api.oqee.net/api/v7/service_plan"
    private const val HEADER = "X-Fbx-Promo-Token"

    /** Une fenetre gratuite : plage de jours + plage horaire quotidienne + jeton attache. */
    data class Fenetre(
        val debutJour: String, val finJour: String,
        val debutHeure: String, val finHeure: String, val token: String) {

        /** Meme comparaison que le web : les formats sont triables tels quels. */
        fun couvre(instantMs: Long): Boolean {
            val instant = horlogeParis(instantMs)
            return debutJour <= instant.first && instant.first <= finJour &&
                debutHeure <= instant.second && instant.second <= finHeure
        }

        /** « 19:00-20:30 » : la plage quotidienne, sans repeter les dates. */
        fun plage(): String = debutHeure.take(5) + "-" + finHeure.take(5)

        /** Borne de fin de la journee en cours, pour la fiche de la grille. */
        fun jusquA(): String = finHeure.take(5)

        /** Le jeton n'est jamais journalise : seule sa longueur est annoncee. */
        fun taillette(): String = "jeton " + token.length + " caracteres"
    }

    @Volatile private var fenetres: Map<Int, List<Fenetre>> = emptyMap()

    /** Canaux du plan -> `external_id` des packs qui les contiennent (regle `ln(...)` du web). */
    @Volatile private var packsParCanal: Map<Int, Set<Int>> = emptyMap()

    /**
     * Drapeau `free_access` publie canal par canal. `libreParDefaut` sert quand le canal ne dit
     * rien : mesure du 07/12, `channels_default.free_access` vaut **true** chez Free, donc un plan
     * pas encore lu ne doit jamais transformer une chaine en claire en chaine cadenastee.
     */
    @Volatile private var libreParCanal: Map<Int, Boolean> = emptyMap()

    /**
     * Canaux marques `from_canalplus` par le plan (mesure du 07/12 : 40, 42/240, 43/241, 44-49,
     * 157-160, 242, 380). Ces chaines ne sont pas licenciees par `license.oqee.net` — ni chez nous,
     * ni chez Free, qui les ouvre dans son lecteur CANAL+ — et ne sont pas cadenassees pour autant.
     */
    @Volatile private var canauxCanalPlus: Set<Int> = emptySet()

    /** `external_id` du pack -> libelle publie par le plan (le plan est public). */
    @Volatile private var nomsDePack: Map<Int, String> = emptyMap()
    @Volatile private var libreParDefaut = true

    /** Le plan a-t-il deja etu lu dans cette session ? */
    @Volatile var lu: Boolean = false
        private set

    private val enCours = AtomicBoolean(false)

    /** Relit le plan (fil arriere-plan). Sans jeton ni cookie : la mesure le montre public. */
    fun refresh(reason: String = "demarrage") {
        if (!enCours.compareAndSet(false, true)) {
            return
        }
        Thread {
            try {
                val answer = NativeHttp.get(ENDPOINT,
                    mapOf("User-Agent" to "freetv-bravia/1.0"))
                if (answer == null || answer.status < 200 || answer.status > 299) {
                    Log.w(TAG, "plan: service_plan sans reponse exploitable " +
                        "(status=${answer?.status ?: "aucune"}) : aucune fenetre gratuite connue")
                    return@Thread
                }
                val result = JSONObject(answer.text()).optJSONObject("result")
                val canaux = result?.optJSONObject("channels")
                if (canaux == null) {
                    Log.w(TAG, "plan: reponse sans result.channels : aucune fenetre connue")
                    return@Thread
                }
                val relues = HashMap<Int, MutableList<Fenetre>>()
                val libres = HashMap<Int, Boolean>()
                val fluxCanalPlus = mutableSetOf<Int>()
                var total = 0
                libreParDefaut = result.optJSONObject("channels_default")
                    ?.optBoolean("free_access", false) ?: false
                for (cle in canaux.keys()) {
                    val canal = canaux.optJSONObject(cle) ?: continue
                    val identifiant = cle.toIntOrNull() ?: continue
                    if (canal.has("free_access")) {
                        libres[identifiant] = canal.optBoolean("free_access", false)
                    }
                    if (canal.optBoolean("from_canalplus", false)) {
                        fluxCanalPlus.add(identifiant)
                    }
                    val promos = canal.optJSONArray("promos") ?: continue
                    for (index in 0 until promos.length()) {
                        val promo = promos.optJSONObject(index) ?: continue
                        val debut = promo.optString("start_date", "")
                        val fin = promo.optString("end_date", "")
                        val heureDebut = promo.optString("daily_start_time", "")
                        val heureFin = promo.optString("daily_end_time", "")
                        val jeton = promo.optString("token", "")
                        if (debut.isEmpty() || fin.isEmpty() || heureDebut.isEmpty() ||
                            heureFin.isEmpty() || jeton.isEmpty()
                        ) {
                            continue
                        }
                        relues.getOrPut(identifiant) { mutableListOf() }
                            .add(Fenetre(debut, fin, heureDebut, heureFin, jeton))
                        total++
                    }
                }
                val packs = HashMap<Int, MutableSet<Int>>()
                val noms = HashMap<Int, String>()
                val parPack = result.optJSONObject("packs")
                if (parPack != null) {
                    for (cle in parPack.keys()) {
                        val pack = parPack.optJSONObject(cle) ?: continue
                        val externe = pack.optInt("external_id", -1)
                        val canauxDuPack = pack.optJSONArray("channels") ?: continue
                        if (externe < 0) {
                            continue
                        }
                        val libelle = pack.optString("name", "")
                        if (libelle.isNotEmpty()) {
                            noms[externe] = libelle
                        }
                        for (index in 0 until canauxDuPack.length()) {
                            val canal = canauxDuPack.optInt(index, -1)
                            if (canal > 0) {
                                packs.getOrPut(canal) { mutableSetOf() }.add(externe)
                            }
                        }
                    }
                }
                fenetres = relues
                packsParCanal = packs
                nomsDePack = noms
                libreParCanal = libres
                canauxCanalPlus = fluxCanalPlus
                lu = true
                Log.i(TAG, "plan: $total fenetre(s) gratuite(s) sur ${relues.size} chaines, " +
                    "${packs.size} canal(aux) dans un pack, " +
                    "${libres.values.count { it }} chaine(s) en acces libre, " +
                    "${fluxCanalPlus.size} chaine(s) CANAL+ (non licenciees par Free) " +
                    "($reason, ${answer.body.size} octets)")
            } catch (t: Throwable) {
                Log.w(TAG, "plan: lecture de service_plan impossible " +
                    "(${t::class.java.simpleName}: ${t.message})")
            } finally {
                enCours.set(false)
            }
        }.apply { name = "oqee-plan"; start() }
    }

    /** Fenetres connues d'une chaine (identifiant OQEE du plan), vides si le plan n'est pas lu. */
    fun fenetresDe(oqee: String): List<Fenetre> =
        fenetres[oqee.toIntOrNull() ?: -1] ?: emptyList()

    /** `external_id` des packs du plan qui contiennent ce canal (vide si le plan n'est pas lu). */
    fun packsDe(oqee: String): Set<Int> = packsParCanal[oqee.toIntOrNull() ?: -1] ?: emptySet()

    /** Libelle publie par le plan pour un pack (le plan est public : un nom n'est pas sensible). */
    fun nomDuPack(externe: Int): String = nomsDePack[externe] ?: ""

    /**
     * Le plan du moment marque-t-il ce canal `from_canalplus` ? Faux quand le plan n'est pas lu :
     * l'appelant retombe alors sur le drapeau embarque (ChannelData.canalplus), comme pour
     * `gratuit`. Si Free rachetait un jour la licence de ces chaines, le plan le dirait et elles
     * redeviendraient zappables sans changer l'APK.
     */
    fun canalPlus(oqee: String): Boolean =
        lu && canauxCanalPlus.contains(oqee.toIntOrNull() ?: -1)

    /** La chaine est-elle en acces libre pour TOUT le monde (drapeau du plan) ? */
    fun gratuit(oqee: String): Boolean =
        libreParCanal[oqee.toIntOrNull() ?: -1] ?: libreParDefaut

    /** Fenetre qui couvre l'instant (le web prend la premiere, dans le meme ordre). */
    fun active(oqee: String, instantMs: Long = System.currentTimeMillis()): Fenetre? =
        fenetresDe(oqee).firstOrNull { it.couvre(instantMs) }

    /**
     * Place (ou retire) l'en-tete de licence pour la chaine qui va demarrer. Appele a chaque cycle
     * du direct : une fenetre qui s'ouvre ou se ferme pendant la lecture est donc prise en compte
     * au renouvellement de licence suivant. Rend un libelle pour le journal, jamais le jeton.
     */
    fun appliquer(channel: ChannelData.Channel?): String {
        if (channel == null) {
            return "chaine inconnue : aucune fenetre"

        }
        val courants = SessionBridge.extraHeaders
        val sans = courants - HEADER
        val fenetre = active(channel.oqee)
        if (fenetre == null) {
            if (courants.containsKey(HEADER)) {
                SessionBridge.extraHeaders = sans
                return "fenetre gratuite terminee : en-tete retire"
            }
            return if (lu) "aucune fenetre gratuite" else "plan non relu : aucune fenetre connue"
        }
        SessionBridge.extraHeaders = sans + (HEADER to fenetre.token)
        return "fenetre ${fenetre.plage()} en cours (${fenetre.taillette()}) : jeton porte"
    }

    /** Date et heure a l'heure de Paris, comme le fait le web avant de comparer. */
    private fun horlogeParis(instantMs: Long): Pair<String, String> {
        val formateur = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.FRANCE)
        formateur.timeZone = TimeZone.getTimeZone("Europe/Paris")
        val formate = formateur.format(Date(instantMs)).split(" ")
        return formate[0] to formate.getOrElse(1) { "00:00:00" }
    }
}
