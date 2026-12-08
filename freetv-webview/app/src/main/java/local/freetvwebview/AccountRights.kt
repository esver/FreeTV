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

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ce que CE compte a le droit de lire, tel que Free le publie lui-meme.
 *
 * Pourquoi : le cadenas de l'application Free ne depend pas du seul drapeau `free_access` du plan.
 * Le bundle de tv.free.fr (web/index-CCrbGUxu.js, releve 04/11 et relu le 07/12) calcule
 * `isLocked = !(freeAccess || entitled)` avec `entitled = ln(canalId, freeboxId, packs, rightsPacks,
 * rightsChannels)` : un canal est accessible si son identifiant de flux est dans `rights.channels`
 * OU si un pack contenant ce canal fait partie des packs du compte. Ces deux listes viennent du
 * point d'entree `GET api/v3/user/rights_proxad`, dont le `result.token` est le JWT porte par
 * l'en-tete `x-fbx-rights-token` de la requete de licence (mesure du 07/12 : 200, 581 octets, jeton
 * de 539 caracteres, les deux identiques). Le payload de ce jeton contient donc deja
 * `rights.packs` et `rights.channels` — une seule source, lue sans requete supplementaire.
 *
 * Mesure du 07/12 qui a declenche ce travail : Eurosport 1 (numero 35, canal 150, flux 1199) est
 * marque `free_access: false` par le plan, n'a AUCUNE fenetre `promos`, mais appartient aux packs
 * 84 / 216 / 226 (external_id 136 « Famille by Canal + Eurosport 1 - offert ») — et sa licence est
 * accordee sur la TV, sans cadenas chez Free. A l'inverse RMC Sport 1 (31, canal 1487) n'est dans
 * aucune fenetre ni aucun pack offert : `need_subscription`, cadenas merite.
 *
 * Mesure du 07/12 au soir (journal `IA/logs/tv-44-licence-refusee-2352.log`) : les chaines que le
 * plan marque `from_canalplus` (44-49) ne passent pas par `license.oqee.net` du tout — les six
 * repondent `HTTP 200` avec un corps de 0 octet et `error.code = "invalid_request"`, en ~0,5 s,
 * alors que 35 Eurosport 1 et 50 Disney Channel recoivent `PlayAllowed=True`. Le bundle web ne fait
 * pas appel a la licence Free pour elles non plus : il monte un lecteur CANAL+ dans une iframe et
 * regarde `auth.tvRights.payload.canal_rights.channels` (releve dans index-CCrbGUxu.js, a cote de
 * `hasCanalPlusRights: vf`). C'est le MEME jeton que celui que nous lisons ; son payload porte donc
 * un deuxieme droit, que `rights.packs` et `rights.channels` ne disent pas — d'ou `canalAbonne`.
 *
 * Regles : aucun jeton, aucun cookie, aucune valeur d'abonnement ne passe dans le journal — seuls
 * des comptes, des noms de champs et des durees de validite sortent dans les logs.
 */
object AccountRights {

    private const val TAG = "FreeTvWebView"

    /** Le point d'entree que le web lui-meme interroge (`USER_TV_RIGHTS` du bundle). */
    private const val ENDPOINT = "https://api.oqee.net/api/v3/user/rights_proxad"

    /** En-tete de la requete de licence : le meme jeton, deja en main sans appeler le reseau. */
    private const val RIGHT_HEADER = "x-fbx-rights-token"

    /** Relance la lecture cinq minutes avant l'expiration du jeton de droits (champ `exp`). */
    private const val GARDE_MS = 5 * 60_000L

    /** `rights.channels` : identifiants de flux (ceux de `Channel.direct`, mesure 07/12). */
    @Volatile private var flux: Set<Int> = emptySet()

    /** `rights.packs` : `external_id` des packs souscrits ou offerts au compte. */
    @Volatile private var packs: Set<Int> = emptySet()

    /**
     * Le compte tient-il un droit CANAL+ ? Le bundle web test l'existence de
     * `payload.canal_rights.channels` (variable `vf`, exposee en `hasCanalPlusRights`) et s'en
     * contente comme booleen : meme test ici, sans regarder les valeurs.
     */
    @Volatile var canalAbonne: Boolean = false
        private set

    /** Fin de validite du jeton de droits (0 si le payload ne dit rien). */
    @Volatile private var expireMs = 0L

    /** Une reponse de droits a-t-elle deja ete lue dans cette session ? */
    @Volatile var connu: Boolean = false
        private set

    private val enCours = AtomicBoolean(false)

    /**
     * Decodage sans reseau du jeton deja capture aupres de la page. Appelle des que la session est
     * chaude : la grille affiche ainsi les bons cadenas des sa premiere carte, sans attendre un
     * aller-retour sur api.oqee.net.
     */
    fun depuisEntetes(source: String) {
        val jeton = SessionBridge.licenseHeaders.entries
            .firstOrNull { it.key.equals(RIGHT_HEADER, true) }?.value
        if (jeton.isNullOrEmpty()) {
            Log.i(TAG, "droits: aucun en-tete $RIGHT_HEADER dans la session capturee " +
                "($source) : lecture de $ENDPOINT indispensable")
            return
        }
        exploiter(jeton, "en-tete $RIGHT_HEADER de la page ($source)")
    }

    /** Relit les droits du compte en arriere-plan (meme appel que le web, avec les en-tetes OQEE). */
    fun refresh(reason: String = "demande", force: Boolean = false) {
        if (!force && (!doitRafraichir())) {
            return
        }
        if (!enCours.compareAndSet(false, true)) {
            return
        }
        Thread {
            try {
                val answer = NativeHttp.get(ENDPOINT, SessionBridge.requestHeaders())
                if (answer == null || answer.status < 200 || answer.status > 299) {
                    Log.w(TAG, "droits: $ENDPOINT sans reponse exploitable " +
                        "(status=${answer?.status ?: "aucune"}) : cadenas laisse aux preuves de licence")
                    return@Thread
                }
                val jeton = JSONObject(answer.text()).optJSONObject("result")
                    ?.optString("token", "").orEmpty()
                if (jeton.isEmpty()) {
                    Log.w(TAG, "droits: reponse sans result.token : cadenas laisse aux preuves de licence")
                    return@Thread
                }
                exploiter(jeton, "$ENDPOINT ($reason)")
            } catch (t: Throwable) {
                Log.w(TAG, "droits: lecture de $ENDPOINT impossible " +
                    "(${t::class.java.simpleName}: ${t.message})")
            } finally {
                enCours.set(false)
            }
        }.apply { name = "oqee-droits"; start() }
    }

    /** Le compte a-t-il un droit explicite sur cette chaine (flux nomme ou pack possede) ? */
    fun entitled(channel: ChannelData.Channel?): Boolean {
        val cible = channel ?: return false
        val identifiantFlux = cible.direct.toIntOrNull()
        if (identifiantFlux != null && flux.contains(identifiantFlux)) {
            return true
        }
        return ServicePlan.packsDe(cible.oqee).any { packs.contains(it) }
    }

    /**
     * Cadenas tel que Free le dessinerait. Faux tant que les droits n'ont pas etus lus : sans
     * preuve, mieux vaut ne rien inventer (le lanceur garde alors les preuves de licence).
     */
    fun isLocked(channel: ChannelData.Channel?): Boolean {
        val cible = channel ?: return false
        if (!connu) {
            return false
        }
        return !(libre(cible) || entitled(cible))
    }

    /** Chaine payante que le compte possede quand meme (pack offert ou souscrit) : bon a afficher. */
    fun inclus(channel: ChannelData.Channel?): Boolean =
        channel != null && connu && !libre(channel) && entitled(channel)

    /**
     * Acces libre pour tout le monde. Le plan lu fait foi (il peut changer entre deux sessions) ;
     * a defaut, la table embarquee `payant` suffit : verifiee identique a `!free_access` sur les
     * 690 numeros du plan du 07/12 (recoupement `IA/data/chaines.tsv` / `service-plan-20261207.json`).
     */
    private fun libre(cible: ChannelData.Channel): Boolean =
        if (ServicePlan.lu) ServicePlan.gratuit(cible.oqee) else !cible.payant

    /** Ligne pour le journal et le bandeau : des comptes et des durees, jamais de valeur. */
    fun resume(): String = if (!connu) {
        "droits du compte inconnus (ni jeton de la page ni $ENDPOINT)"
    } else {
        "droits du compte : ${packs.size} pack(s), ${flux.size} flux(s)" +
            (if (canalAbonne) " + canal_rights" else "") +
            if (expireMs > 0L) ", valables encore ${remainingMinutes()} min" else ""
    }

    /** Minutes restantes avant la fin de validite du jeton de droits. */
    private fun remainingMinutes(): Long =
        ((expireMs - System.currentTimeMillis() + 59_999L) / 60_000L).coerceAtLeast(0L)

    /** Faut-il relire ? (jamais lu, ou jeton bientot perime) */
    fun doitRafraichir(): Boolean =
        !connu || (expireMs > 0L && expireMs - System.currentTimeMillis() < GARDE_MS)

    // ---- lecture du jeton ------------------------------------------------------------

    /** Le jeton lu (en-tete ou reponse) alimente les deux listes ; sa valeur n'est jamais affichee. */
    private fun exploiter(jeton: String, source: String): Boolean {
        if (jeton.isEmpty()) {
            return false
        }
        val corps = payload(jeton)
        if (corps == null) {
            Log.w(TAG, "droits: jeton de ${jeton.length} caracteres non decomposable ($source)")
            return false
        }
        // Droit CANAL+ : present meme quand le payload ne dirait rien des `rights` habituels.
        val canal = canalRights(corps)
        if (canal != null) {
            canalAbonne = canal.length() > 0
            Log.i(TAG, "droits: canal_rights present (${canal.length()} entree(s), " +
                "champs=" + noms(corps) + ", source=$source)")
        }
        val droits = corps.optJSONObject("rights")
        if (droits == null) {
            Log.w(TAG, "droits: payload sans objet rights (champs=" + noms(corps) + ") : " +
                "cadenas laisse aux preuves de licence")
            return false
        }
        flux = entiers(droits.optJSONArray("channels"))
        packs = entiers(droits.optJSONArray("packs"))
        expireMs = if (corps.has("exp")) corps.optLong("exp", 0L) * 1_000L else 0L
        connu = true
        Log.i(TAG, "droits: ${packs.size} pack(s), ${flux.size} flux(s) " +
            "(champs rights=" + noms(droits) + ", source=$source)")
        // Les LIBELLES des packs viennent du plan public : un nom de pack n'est pas une donnee
        // sensible (c'est ce que Free affiche dans « Gerer mes abonnements ») et sans lui le banc
        // ne peut pas deviner lequel des quatre packs capables d'ouvrir 35 et 555 le compte possede.
        if (packs.isNotEmpty()) {
            Log.i(TAG, "droits: packs du compte = " + packs.sorted().joinToString(", ") { externe ->
                val libelle = ServicePlan.nomDuPack(externe)
                "$externe" + if (libelle.isEmpty()) "" else " « $libelle »"
            })
        }
        return true
    }

    /** Deuxieme segment du JWT (base64url), decode en JSON. */
    private fun payload(jeton: String): JSONObject? {
        val parties = jeton.split('.')
        if (parties.size < 2) {
            return null
        }
        return try {
            val nu = Base64.decode(parties[1],
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            JSONObject(String(nu, Charsets.UTF_8))
        } catch (t: Throwable) {
            Log.d(TAG, "droits: payload illisible (${t::class.java.simpleName})")
            null
        }
    }

    /**
     * `canal_rights` du payload, aux deux ecritures ou le bundle peut le placer : `payload
     * .canal_rights.channels` (la forme lue dans index-CCrbGUxu.js) ou `payload.rights
     * .canal_rights.channels`. Nul quand le jeton n'en dit rien : `canalAbonne` garde alors sa
     * valeur, un jeton suivant sans ce champ ne doit pas effacer un droit deja vu.
     */
    private fun canalRights(corps: JSONObject): JSONArray? =
        corps.optJSONObject("canal_rights")?.optJSONArray("channels")
            ?: corps.optJSONObject("rights")?.optJSONObject("canal_rights")?.optJSONArray("channels")

    /** Liste d'entiers acceptee aussi en chaines (le bundle melange les deux). */
    private fun entiers(tableau: JSONArray?): Set<Int> {
        if (tableau == null) {
            return emptySet()
        }
        val vus = mutableSetOf<Int>()
        for (index in 0 until tableau.length()) {
            (tableau.opt(index)?.toString()?.trim()?.toIntOrNull())?.let { vus.add(it) }
        }
        return vus
    }

    /** Noms des champs, jamais leurs valeurs. */
    private fun noms(objet: JSONObject): String = objet.keys().asSequence().joinToString(",")
}
