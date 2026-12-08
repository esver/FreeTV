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

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Selection des chaines du direct, navigable a la telecommande, dans la presentation de Free TV :
 * sections par categorie, logo officiel de la chaine, numero, nom, couleur d'accent du plan de
 * service et programme en cours (EPG public).
 *
 * La liste vient de la table embarquee (ChannelData, generee par IA/tools/chaine-map.py depuis
 * l'API publique api/v7/service_plan) ; les logos viennent du meme plan (icon_dark, telecharges
 * par IA/tools/logos-tv.py). numeros, noms, identifiants et images publics seulement.
 *
 * Comportement telecommande :
 *  - fleches : parcourir la grille (le defilement suit le focus). Au bout d'une rangee, la fleche
 *    droite passe en debut de rangee suivante et la gauche en fin de rangee precedente : on balaie
 *    tous les numeros dans l'ordre sans jamais quitter les cartes, comme l'application Free ;
 *  - OK : lire la chaine active,
 *  - 0-9 : numero de chaine, comme sur une telecommande (un numero unique demarre la lecture),
 *  - Prog + / Prog - : chaine suivante ou precedente dans l'ordre des numeros (le curseur bouge,
 *    OK lance ; dans le lecteur ces memes touches zappent vraiment),
 *  - OK maintenu sur une carte (ou Menu/Etoile sur les telecommandes qui ont ces touches) : mettre
 *    la chaine sous le curseur en favori (une section « Favoris » ouvre alors la grille, et les
 *    cartes favorites portent un badge etoile). L'appui long est le seul raccourci disponible sur la
 *    RMT-TX100D de l'utilisateur, qui n'envoie ni Menu ni Etoile (mesure 08/12). L'etoile en haut a
 *    droite de l'entete n'est qu'un temoin de l'etat : elle ne se selectionne plus depuis 1.6.8,
 *    parce qu'elle laissait croire qu'elle favorisait « la chaine du moment »,
 *  - Info (ou la touche « ? », qui livre KEYCODE_TV_TELETEXT sur cette telecommande) : choisir la
 *    region d'un numero regional (mesure : 3 France 3),
 *  - Retour : quitter l'application (ou refermer la liste des regions quand elle est ouverte).
 *
 * L'ecran s'appuie sur la session deja echauffee par MainActivity (WebView officiel de Free) :
 * les en-tetes de licence memorises par SessionBridge sont reutilises tels quels. Rien de ce
 * qui touche a l'authentification n'est journalise.
 */
class ChannelLauncherActivity : Activity() {

    companion object {
        private const val TAG = "FreeTvWebView"
        private const val COLUMNS = 6
        /**
         * Cartes gardees pretes au-dela de l'ecran. Avec les 690 numeros du plan embarques depuis
         * le 07/12, toutes les cartes ne peuvent pas exister d'un coup : la BRAVIA 2015 ne rend
         * plus une grille au-dela de quelques milliers de pixels cote GPU, et 690 vues coutent la
         * memoire que le direct utilise (mesure `dalvik.vm.heapgrowthlimit` : 192 Mo).
         */
        private const val CARD_CACHE = 12
        /** Onglets de categories par rangee : deux rangees pour les treize du plan. */
        private const val TABS_PER_ROW = 7
        /**
         * Rythme de relecture de l'EPG sur les cartes : 1 min. L'appel reseau de l'EPG global
         * est cache 5 min dans Epg, ce rythme ne coute donc qu'un parcours de la grille a la TV.
         */
        private const val GRID_REFRESH_MS = 60_000L
        /** Fenetre de saisie d'un numero a la telecommande (partagee avec le lecteur). */
        const val DIGIT_WINDOW_MS = 1_500L

        /** Fond et accents de l'interface Free TV (theme-color mesure dans index.html). */
        private const val COLOR_BACKGROUND = "#12161B"
        private const val COLOR_CARD = "#1B2027"
        private const val COLOR_CARD_FOCUSED = "#252C35"
        private const val COLOR_TEXT = "#FFFFFF"
        private const val COLOR_TEXT_DIM = "#9FB2C4"
        private const val COLOR_TEXT_FAINT = "#6C7A89"
        private const val COLOR_ACCENT = "#0FCCCE"
        /** Texte pose sur une pastille d'accent : le fond de l'interface, pour rester lisible. */
        private const val COLOR_ON_ACCENT = "#0B1116"

        /**
         * Touches qui basculent un favori. Les telcommandes de BRAVIA ne sont pas uniformes :
         * aucune ne porte d'etoile, beaucoup nomment cette touche « Options » ou « Guide ».
         * Toutes sont acceptees, et le bouton etoile de l'entete fait la meme chose aux seules
         * fleches + OK. Les touches inconnues sont journalisees (IA/tools/grille-check.sh) pour
         * etre cabiees sur la telcommande reelle.
         *
         * Les quatre touches couleur en sont exclues (mesure utilisateur : la RMT-TX100D les
         * livre bien) : elles sont reservees au direct, ou elles reglent la synchro, la piste
         * audio, le programme et les sous-titres (voir NativePlayerActivity.onKeyDown).
         */
        private val FAVORITE_KEYS = setOf(
            KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE,
            // Les deux « touches de menu » des telcommandes de teleiseur (mesure : ce sont les
            // seules constantes Android pour ce que Sony nomme Options).
            KeyEvent.KEYCODE_TV_CONTENTS_MENU, KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU,
            KeyEvent.KEYCODE_MEDIA_TOP_MENU,
        )

        /**
         * Onglet « Toutes les chaines » : les 690 numeros du plan tries par numero. C'est le
         * premier onglet de l'application Free (mesure dans le JS de tv.free.fr : la barre est
         * « Toutes les chaines », « Favoris », puis les categories) et le seul chemin vers les
         * numeros des categories sans bandeau (etrangere 300, adulte 27, generaliste 29).
         */
        private const val TAB_ALL = ""

        /** Onglet des favoris : toujours present, comme chez Free (vide = une ligne d'aide). */
        private const val TAB_FAVORITES = "*"

        /** Libelle d'un action de touche, pour la trace de mesure (KeyEvent n'a pas d'equivalent). */
        private fun actionLabel(action: Int): String = when (action) {
            KeyEvent.ACTION_DOWN -> "down"
            KeyEvent.ACTION_UP -> "up"
            KeyEvent.ACTION_MULTIPLE -> "multiple"
            else -> "action$action"
        }

        /**
         * Fenetre pendant laquelle une lecture est refusee apres un favori bascule par appui long
         * (voir `dernierFavoriLong`). Assez large pour couvrir le relachement et les repetitions
         * de touche, assez courte pour qu'un OK volontaire juste apres passe sans frustration.
         */
        private const val FAVORI_LONG_GUARD_MS = 1500L

        /**
         * Onglets de categories : seules les categories que le plan place dans son bandeau
         * (`order_in_channel_tab >= 0`) ont un onglet, dans ce rang. Le plan du 07/12 en pose
         * huit (cinema 1, sport 2, entertainment 3, kids 4, news 5, vod 6, music 7, local 8) et
         * laisse a -1 generaliste, etrangere, adulte, premium et mosaic : pas d'onglet chez Free.
         */
        private val CATEGORY_TABS: List<Pair<String, String>> by lazy {
            ChannelData.CATEGORIES.filter { it.tab >= 0 }.sortedBy { it.tab }.map { it.id to it.label }
        }
    }

    /** Grille affichee : les numeros regionaux portent la region retenue (voir render). */
    private var channels = emptyList<ChannelData.Channel>()
    /** Grille deroulante : numeros de l'onglet retenu, adaptateur et conteneurs. */
    private var gridItems: List<ChannelData.Channel> = emptyList()
    private var gridRecycler: RecyclerView? = null
    private var gridAdapter: GrilleAdapter? = null
    /** Etat vide affiche par-dessus la grille quand l'onglet n'a aucun numero (Favoris). */
    private var gridEmpty: TextView? = null
    /** Onglets affiches (cle, libelle, numeros) et onglet retenu. */
    private var tabs = emptyList<Tab>()
    private var activeTab = TAB_ALL
    /** Boutons d'onglets au-dessus de la grille, par cle d'onglet. */
    private val tabViews = HashMap<String, TextView>()
    /** Programmation rendue sur les cartes, relue a chaque rafraichissement (Epg.requestGrid). */
    private var schedules = emptyMap<Int, Epg.Schedule>()
    private val gridHandler = Handler(Looper.getMainLooper())
    /** Choix de region en cours (non nul = la grille est remplacee par la liste des regions). */
    private var pickerFor: ChannelData.Channel? = null
    private val pickerCards = ArrayList<TextView>()
    private val pickerCodes = ArrayList<String?>()
    private lateinit var root: LinearLayout
    private lateinit var favoriteButton: TextView
    /** Numeros memorises par SyncStore : relus a chaque affichage de la grille. */
    private var favorites = emptySet<Int>()
    /** Numeros dont la licence a ete refusee au moins une fois (voir SyncStore.licenceBloquee). */
    private var licenceBloquee = emptySet<Int>()
    /** Numeros dont une licence a ete accordee au moins une fois (voir SyncStore.licenceOk). */
    private var licenceAccordee = emptySet<Int>()
    /** Les droits du compte etaient-ils deja lus quand la grille a ete dessinee ? */
    private var droitsDessines = false
    private lateinit var title: TextView
    private lateinit var info: TextView
    private lateinit var program: TextView
    private var typed = ""

    /**
     * Le relachement de OK qui suit un appui long doit etre consomme. Mesure du 08/12 sur la
     * BRAVIA, signale par l'utilisateur : l'appui long ajoute bien le favori, mais la chaine se
     * lance au relachement — sur Android 7, `View.onKeyUp` appelle `performClick()` sur
     * DPAD_CENTER sans regarder que le clic long vient d'etre traite (`PFLAG2_PREVENT_CLICK_FROM_PRESS`
     * n'est pose que dans le chemin tactile). Le lanceur voit donc l'evenement AVANT l'arbre de
     * vues, dans `dispatchKeyEvent`, et l'y arrete.
     */
    private var relachementOKApuiLong = false

    /**
     * Horodatage du dernier favori bascule par appui long. Mesure du 08/12, deuxieme passe : le
     * relachement filtre ne suffit pas — le premier geste etait propre, mais les suivants ont
     * lance la chaine quand meme (par un OK repete, ou par le clic de la carte recyclee apres la
     * reconstruction de la grille). `launch` refuse donc toute lecture dans la fenetre qui suit le
     * geste : un appui long ne doit JAMAIS demarrer une chaine, peu importe par quel chemin la
     * demande arrive.
     */
    private var dernierFavoriLong = 0L

    /** Chaine adulte en attente du code parental (voir start / onActivityResult). */
    private var pendingAdult: ChannelData.Channel? = null
    /** Numero d'appel de la fenetre de code parental. */
    private val requestParentalCode = 41
    private var typedAt = 0L
    private val digitHandler = Handler(Looper.getMainLooper())
    private var focused: ChannelData.Channel? = null
    private var resume: ChannelData.Channel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(COLOR_BACKGROUND))
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        setContentView(root)

        channels = ChannelMap.listedChannels(this)
        // Le lanceur se pose sur la derniere chaine lue : un seul OK pour reprendre le direct.
        // Seulement si CE moteur sait la lire, mesure du 08/12 : la grille se posait sur la 44
        // CANAL+ parce qu'un zapping y etait passe (licence refusee dans la foulee) — la fiche,
        // l'etoile temoin et le curseur annoncaient donc une chaine qu'aucun decodeur n'ouvre.
        // La preference est conservee telle quelle : si une fenetre de promo rendait la 44 lisible,
        // la reprise reprendrait ses droits.
        val reprise = SyncStore.lastChannel(this)?.takeIf { last ->
            channels.any { it.number == last.number }
        }
        val repriseLisible = reprise?.takeUnless { ChannelAccess.nonLisible(this, it) }
        if (reprise != null && repriseLisible == null) {
            Log.i(TAG, "launcher: reprise ignoree : ${reprise.describe()} n'est pas lisible par ce " +
                "moteur (cadenas ferme ou flux CANAL+) — le curseur se pose sur le premier numero")
        }
        resume = repriseLisible
        render((resume ?: channels.firstOrNull())?.number ?: 0)
        describe(resume ?: channels.firstOrNull(), resumed = resume != null)
        refreshGridPrograms()
        Log.i(TAG, "launcher: ${channels.size} chaines, ${ChannelLogos.count(this)} logos embarques, " +
            "${favorites.size} favoris, ${SessionBridge.summary()}")
    }

    /**
     * Construit la grille : entete, fiche de la chaine active, puis les sections (Favoris en
     * premier, puis les categories du plan de service). Appelee aussi apres un favori bascule,
     * avec la meme carte sous le curseur.
     */
    private fun render(focusNumber: Int) {
        root.removeAllViews()
        // La grille est detruite avec l'ecran : les references doivent partir avec elle, sinon
        // applyGridPrograms relirait des cartes detachees.
        gridRecycler = null
        gridEmpty = null
        pickerCards.clear()
        pickerCodes.clear()
        tabViews.clear()
        favorites = SyncStore.favorites(this)
        // Le menage se lit avant les preuves : une preference heritee d'un bug corrige ne doit
        // pas dessiner un etat faux sur la grille (voir SyncStore.nettoyerPreuvesCanal).
        SyncStore.nettoyerPreuvesCanal(this)
        licenceBloquee = SyncStore.licenceBloquee(this)
        licenceAccordee = SyncStore.licenceOk(this)
        droitsDessines = AccountRights.connu
        channels = ChannelMap.listedChannels(this)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Free TV"
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 22f
            typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
            setPadding(0, 0, dp(10), 0)
        })
        header.addView(View(this).apply {
            setBackgroundColor(Color.parseColor(COLOR_ACCENT))
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(22))
        })
        header.addView(TextView(this).apply {
            text = "  direct"
            setTextColor(Color.parseColor(COLOR_ACCENT))
            textSize = 13f
        })
        header.addView(TextView(this).apply {
            text = "${channels.size} chaines · ${favorites.size} favoris"
            setTextColor(Color.parseColor(COLOR_TEXT_FAINT))
            textSize = 12f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        root.addView(header)

        // Temoin de l'etat favori de la chaine sous le curseur, plus une cible. Demande du 08/12 :
        // cette « etoile en haut a droite » avait l'air d'un bouton qui mettrait « la chaine du
        // moment » en favori, alors qu'elle suit la carte sous le curseur — et le seul raccourci sur
        // la RMT-TX100D est l'appui long sur la carte. Elle reste affichee (l'etat se lit du premier
        // coup d'oeil) mais sort du deplacement.
        favoriteButton = TextView(this).apply {
            text = "\u2605"
            setTextColor(Color.parseColor(COLOR_ACCENT))
            textSize = 15f
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(3), dp(12), dp(3))
        }
        drawFavoriteButton()
        if (pickerFor == null) {
            root.addView(favoriteButton, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.END })
        }

        title = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 20f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setPadding(0, dp(5), 0, 0)
        }
        info = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_TEXT_DIM))
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 1, 0, dp(4))
        }
        program = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_ACCENT))
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(4))
        }
        root.addView(title)
        root.addView(info)
        root.addView(program)

        if (pickerFor != null) {
            renderRegionPicker(pickerFor!!)
            return
        }

        // Bandeau d'onglets, comme dans l'application Free : « Toutes les chaines » en premier,
        // « Favoris », puis les categories que le plan place dans son bandeau.
        tabs = buildTabs()
        val tab = tabs.firstOrNull { it.key == activeTab } ?: tabs.first()
        activeTab = tab.key
        gridItems = tab.items
        val anchor = gridItems.indexOfFirst { it.number == focusNumber }
        root.addView(buildTabBar(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(buildGrid(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        renderGrid(anchor)

        root.addView(TextView(this).apply {
            text = "Fleches : parcourir    Prog +/- : chaine    OK : lire    0-9 : numero    " +
                "OK maintenu : favori    Info : région    Retour : quitter"
            setTextColor(Color.parseColor(COLOR_TEXT_FAINT))
            textSize = 12f
            setPadding(0, dp(5), 0, 0)
        })

        // Une grille reconstruite (favori, region) retrouve sa programmation sans rappel reseau.
        // Les cartes s'habillent au bind : il ne reste qu'a relire celles deja a l'ecran, une fois
        // le premier layout passe.
        gridRecycler?.post { applyGridPrograms() }
    }

    /** Un onglet du bandeau : cle, libelle affiche par Free, numeros qu'il contient. */
    private class Tab(val key: String, val label: String, val items: List<ChannelData.Channel>)

    /**
     * Onglets dans l'ordre du bandeau de l'application Free : « Toutes les chaines » (les 690
     * numeros du plan, tries par numero), « Favoris », puis les categories que le plan place dans
     * son bandeau. Une categorie sans chaine embarquee n'a pas d'onglet : le plan annonce une
     * categorie VOD dont aucune entree n'est un direct.
     */
    private fun buildTabs(): List<Tab> {
        val out = ArrayList<Tab>()
        out.add(Tab(TAB_ALL, "Toutes les chaînes", channels))
        out.add(Tab(TAB_FAVORITES, "Favoris",
            channels.filter { it.number in favorites }.sortedBy { it.number }))
        for ((category, label) in CATEGORY_TABS) {
            val inCategory = channels.filter { it.category == category }
            if (inCategory.isNotEmpty()) {
                out.add(Tab(category, label, inCategory))
            }
        }
        return out
    }

    /**
     * La grille : une RecyclerView de six cartes par rangee, comme l'application Free (son APK
     * rend ses chaines dans `channel_item.xml`). Seules les rangees a l'ecran existent : les 690
     * numeros du plan ne tiennent ni dans le GPU de la BRAVIA 2015, ni dans ses 192 Mo de heap.
     * Plus de cartes « chaines precedentes / suivantes » : la telecommande n'a ni molette ni
     * touche de page, donc le balayage aux fleches doit traverser toute la numeration (voir
     * wrapGridFocus).
     */
    private fun buildGrid(): android.widget.FrameLayout {
        val recycler = RecyclerView(this).apply {
            setItemViewCacheSize(CARD_CACHE)
            itemAnimator = null
            // La carte sous le curseur grossit de 6 %, donc deborde d'environ 3 dp hors de sa case
            // (marges de 2 dp). Sans cet espace reserve, la premiere colonne perd son contour a
            // gauche et la premiere rangee en haut (signale par l'utilisateur sur la 1.6.0, sur la
            // carte du coin haut gauche) : le RecyclerView rognerait ce debord sur ses propres bords.
            // reserve + clipToPadding = false = le debord se peint dans la marge interieure.
            setPadding(dp(5), dp(5), dp(5), dp(5))
            clipToPadding = false
            clipChildren = false
            layoutManager = GridLayoutManager(this@ChannelLauncherActivity, COLUMNS)
        }
        val adapter = GrilleAdapter()
        gridAdapter = adapter
        recycler.adapter = adapter
        gridRecycler = recycler
        val empty = TextView(this).apply {
            // Etat vide de l'onglet Favoris, comme l'application Free (« Votre liste de favoris
            // est vide ») : la touche qui ajoute un favori est rappelee a l'ecran.
            setTextColor(Color.parseColor(COLOR_TEXT_DIM))
            textSize = 13f
            setPadding(0, dp(10), 0, dp(10))
            visibility = View.GONE
        }
        gridEmpty = empty
        drawGridEmpty()
        return android.widget.FrameLayout(this).apply {
            addView(recycler, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(empty, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
    }

    /** Etat vide de l'onglet : Favoris sans favori rappelle la touche Menu, comme chez Free. */
    private fun drawGridEmpty() {
        val empty = gridEmpty ?: return
        empty.text = (if (activeTab == TAB_FAVORITES)
            "Liste de favoris vide    ·    OK maintenu sur une chaine pour en ajouter"
        else
            "Aucune chaine dans cet onglet")
        empty.visibility = if (gridItems.isEmpty()) View.VISIBLE else View.GONE
    }

    /**
     * Redessine la grille (onglet presse, favori bascule, region, droits du compte) : l'adaptateur
     * relit `gridItems` et la chaine retenue revient en haut de la grille, au meme endroit.
     */
    private fun renderGrid(anchor: Int) {
        drawGridEmpty()
        gridAdapter?.notifyDataSetChanged()
        val recycler = gridRecycler ?: return
        if (anchor in gridItems.indices) {
            (recycler.layoutManager as? GridLayoutManager)?.scrollToPositionWithOffset(anchor, 0)
        }
        // Le layout n'a pas encore eu lieu : le curseur se pose des que la carte existe.
        recycler.post { requestFocusAt(anchor) }
    }

    /**
     * Pose le curseur sur la carte de cet index, en l'amenant d'abord a l'ecran. Faux quand la
     * carte n'existe pas encore (layout a venir) ou quand l'index n'est pas dans l'onglet :
     * l'appelant garde alors la fiche affichee, sans curseur.
     */
    private fun requestFocusAt(index: Int, attempt: Int = 0): Boolean {
        val recycler = gridRecycler ?: return false
        if (index !in gridItems.indices) {
            return false
        }
        val holder = recycler.findViewHolderForAdapterPosition(index)
        if (holder == null) {
            (recycler.layoutManager as? GridLayoutManager)?.scrollToPosition(index)
            if (attempt < 4) {
                recycler.post { requestFocusAt(index, attempt + 1) }
            }
            return false
        }
        return holder.itemView.requestFocus()
    }

    /**
     * Temoin de l'entete : la chaine sous le curseur est-elle en favori (pastille pleine d'accent,
     * etoile sombre) ou non (contour accent) ? Depuis le 08/12 elle ne se selectionne plus : son
     * role est de dire l'etat, le geste est l'appui long sur la carte (ou Menu/Etoile sur les
     * telecommandes qui ont ces touches). Le libelle long reste dans la description, lu par la sonde
     * uiautomator comme par le lecteur d'ecran.
     */
    private fun drawFavoriteButton() {
        if (!::favoriteButton.isInitialized) {
            return
        }
        val number = (focused ?: resume)?.number
        val retenu = number != null && number in favorites
        favoriteButton.isSelected = retenu
        favoriteButton.setTextColor(Color.parseColor(if (retenu) COLOR_ON_ACCENT else COLOR_ACCENT))
        favoriteButton.background = chip(
            if (retenu) COLOR_ACCENT else COLOR_CARD, 6, Color.parseColor(COLOR_ACCENT), 1)
        favoriteButton.contentDescription = "favori" + (if (number != null) " chaine $number" else "") +
            (if (retenu) " : deja en favori (OK maintenu sur la carte pour retirer)"
            else " : pas en favori (OK maintenu sur la carte pour ajouter)")
    }

    /**
     * Amene le curseur sur la carte de cette chaine, en la faisant defiler si elle est hors
     * ecran. Faux quand elle n'est pas dans l'onglet affiche : l'appelant garde la fiche.
     */
    private fun focusCard(channel: ChannelData.Channel): Boolean {
        val index = gridItems.indexOfFirst { it.number == channel.number }
        if (index < 0) {
            return false
        }
        return requestFocusAt(index)
    }

    /**
     * Montee depuis la premiere rangee de la grille : le curseur se pose sur l'onglet RETENU, pas
     * sur l'onglet géometriquement au-dessus de la carte (signale par l'utilisateur le 07/12 : avec
     * six colonnes et sept onglets sur deux rangees, la fleche du haut atterrissait sur un onglet
     * qui ne pilotait pas la grille affichee, et OK changeait d'onglet sans que l'on sache lequel).
     * Faux ailleurs (curseur ailleurs qu'en tete de grille, ou onglet introuvable) : la fleche
     * reste au systeme de focus, qui sait monter vers l'etoile de l'entete.
     */
    private fun focusActiveTab(): Boolean {
        val recycler = gridRecycler ?: return false
        val focus = currentFocus ?: return false
        val carte = recycler.findContainingItemView(focus) ?: return false
        val index = recycler.getChildAdapterPosition(carte)
        if (index == RecyclerView.NO_POSITION || index >= COLUMNS) {
            return false
        }
        val tab = tabViews[activeTab] ?: return false
        val label = tabs.firstOrNull { it.key == activeTab }?.label ?: activeTab
        Log.d(TAG, "launcher: montee depuis la 1re rangee -> onglet retenu « $label »")
        return tab.requestFocus()
    }

    /**
     * Balayage d'une rangee a l'autre, comme l'application Free : au bord droit d'une rangee la
     * fleche droite pose le curseur sur la premiere carte de la rangee suivante, et pareil a
     * gauche vers la fin de la rangee precedente. Le systeme de focus ne le fait pas — la carte
     * visee est en bas a gauche, hors du cone de recherche de la direction — et la telecommande
     * n'a ni molette ni touche de page : ce balayage est le seul moyen de parcourir les 690
     * numeros dans l'ordre. Faux sinon, la fleche reste au systeme (la montee vers les onglets
     * en tete de grille doit continuer de marcher).
     */
    private fun wrapGridFocus(delta: Int): Boolean {
        val recycler = gridRecycler ?: return false
        if (gridItems.isEmpty()) {
            return false
        }
        // Le curseur est peut-etre ailleurs (onglets, etoile) : on ne wrappe que depuis une carte.
        val focus = currentFocus ?: return false
        val carte = recycler.findContainingItemView(focus) ?: return false
        val index = recycler.getChildAdapterPosition(carte)
        if (index == RecyclerView.NO_POSITION) {
            return false
        }
        if (delta > 0 && index % COLUMNS != COLUMNS - 1) {
            return false
        }
        if (delta < 0 && index % COLUMNS != 0) {
            return false
        }
        val target = index + delta
        if (target !in gridItems.indices) {
            // Bout de l'onglet (la derniere rangee est souvent incomplete) : la touche se consomme
            // ici plutôt que de laisser le systeme de focus échapper du curseur vers les onglets.
            program.text = if (delta > 0) "fin de l'onglet · ${gridItems.size} chaines"
                else "debut de l'onglet · ${gridItems.size} chaines"
            Log.d(TAG, "launcher: balayage hors de l'onglet (index $index, " +
                "${gridItems.size} chaines)")
            return true
        }
        val channel = gridItems[target]
        // La fiche bascule immediatement : si la carte n'est pas encore la, le curseur l'aura une
        // frame plus tard mais l'ecran a deja suivi la numeration.
        focused = channel
        describe(channel)
        askProgram(channel)
        Log.d(TAG, "launcher: balayage " + (if (delta > 0) "droite" else "gauche") +
            " index $index -> $target (${channel.number})")
        return requestFocusAt(target)
    }

    /**
     * Bandeau d'onglets au-dessus de la grille : memes libelles et meme ordre que l'application
     * Free. Deux rangees quand les libelles ne tiennent pas en une, les telecommandes n'ayant ni
     * molette ni touche de page.
     */
    private fun buildTabBar(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var index = 0
        while (index < tabs.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (tab in tabs.subList(index, minOf(tabs.size, index + TABS_PER_ROW))) {
                val view = TextView(this).apply {
                    text = tab.label
                    textSize = 11f
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    setPadding(dp(3), dp(5), dp(3), dp(5))
                    setOnClickListener { selectTab(tab.key) }
                    // Sans cette ecoute, seul l'onglet RETENU changeait d'aspect : deplacer le
                    // curseur sur le bandeau ne montrait rien (le bug remonte par l'utilisateur).
                    setOnFocusChangeListener { _, _ -> drawTab(tab.key) }
                }
                tabViews[tab.key] = view
                row.addView(view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            // Mesure 07/12 sur la BRAVIA : sans remplissage, la deuxieme rangee (Musique, Locale)
            // etire ses deux libelles sur toute la largeur (912 px contre 254 en premiere rangee).
            for (filler in 0 until (TABS_PER_ROW - (minOf(tabs.size, index + TABS_PER_ROW) - index))) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
            index += TABS_PER_ROW
        }
        highlightTab()
        return box
    }

    /**
     * Onglet presse : la grille prend les numeros de cet onglet. La chaine sous le curseur y est
     * elle reste sous le curseur (le numero 6 lu est a la fois dans « Toutes » et dans « Infos ») ;
     * sinon le curseur se pose sur le premier numero de l'onglet.
     */
    private fun selectTab(key: String): Boolean {
        val tab = tabs.firstOrNull { it.key == key } ?: return false
        if (tab.key != activeTab) {
            activeTab = tab.key
            gridItems = tab.items
            highlightTab()
            renderGrid(gridItems.indexOfFirst { it.number == focused?.number })
        }
        val target = gridItems.firstOrNull { it.number == focused?.number } ?: gridItems.firstOrNull()
        if (target != null) {
            focused = target
            if (!focusCard(target)) {
                describe(target)
                askProgram(target)
            }
        }
        return true
    }

    /** Redessine tout le bandeau (appele quand l'onglet retenu change). */
    private fun highlightTab() {
        for (key in tabViews.keys) {
            drawTab(key)
        }
    }

    /**
     * Etat d'un onglet, les deux informations se cumulent :
     * - retenu : pastille pleine d'accent, texte sombre (c'est lui qui pilote la grille) ;
     * - sous le curseur : trait blanc de 2 dp et texte en gras (c'est la ou OK va tomber).
     * L'attribut `selected` est pose pour que la sonde uiautomator le lise sans ambiguite.
     */
    private fun drawTab(key: String) {
        val view = tabViews[key] ?: return
        val active = key == activeTab
        val focused = view.hasFocus()
        view.isSelected = active
        view.setTextColor(Color.parseColor(when {
            active -> COLOR_ON_ACCENT
            focused -> COLOR_TEXT
            else -> COLOR_TEXT_DIM
        }))
        view.typeface = if (focused) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        view.background = chip(
            if (active) COLOR_ACCENT else COLOR_CARD, 6,
            when {
                focused -> Color.parseColor(COLOR_TEXT)
                active -> Color.parseColor(COLOR_ACCENT)
                else -> Color.parseColor("#2A3440")
            },
            if (focused) 2 else 1
        )
        val libelle = tabs.firstOrNull { it.key == key }?.label ?: key
        view.contentDescription = "onglet $libelle" + if (active) " (retenu)" else ""
    }

    /**
     * Carte d'une chaine : logo officiel, badge du numero, nom, barre de la couleur annoncee par
     * le plan de service. Le focus agrandit la carte et reprend l'accent de la chaine.
     *
     * La vue est construite une fois puis recyclee, comme dans `channel_item.xml` de l'APK Free :
     * les badges (etoile, cadenas, « 18 », heure de fenetre gratuite) existent toujours et sont
     * seulement masques au bind (voir bindCarte). Une carte qui passe d'une chaine a une autre ne
     * doit donc rien laisser trainer de la precedente.
     */
    private fun createCarte(): CarteHolder {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(dp(6), dp(5), dp(6), dp(4))
        }

        val logoBox = android.widget.FrameLayout(this)
        val logo = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(36)
        }
        logoBox.addView(logo, android.widget.FrameLayout.LayoutParams(dp(104), dp(36)))
        val numero = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 12f
            setPadding(dp(5), dp(1), dp(5), dp(1))
        }
        logoBox.addView(numero, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            // Le numero se lit en bas a droite du logo, comme dans channel_item.xml de l'APK Free.
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.BOTTOM))
        val etoile = TextView(this).apply {
            text = "\u2605"
            textSize = 15f
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
        }
        logoBox.addView(etoile, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            // L'etoile cote le coin haut gauche au cadenas, comme dans channel_item.xml.
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.BOTTOM))
        // Cadenas comme chez Free, au caractere pres : `(channel.isLocked) && <Lock isOpen={!!promos}/>`
        // (web/index-CCrbGUxu.js, deux occurrences : LiveChannelThumbnail et ZapListChannelThumbnail).
        // Donc aucune marque quand le compte a le droit de lire la chaine (35 Eurosport 1, 555 Love
        // Nature par pack offre), cadenas OUVERT si le plan lui prete neamoins une fenetre gratuite
        // - la encore le web regarde `promos` sans tester l'heure -, cadenas ferme sinon.
        val cadenas = ImageView(this).apply {
            // 24 dp du dessin materiel ramenes a la taille d'un coin de logo.
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        logoBox.addView(cadenas, android.widget.FrameLayout.LayoutParams(dp(15), dp(15),
            Gravity.START or Gravity.TOP))
        val dixHuit = TextView(this).apply {
            text = "18"
            contentDescription = "contenu pour adultes"
            setTextColor(Color.parseColor("#FF6B6B"))
            textSize = 11f
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
        }
        logoBox.addView(dixHuit, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.TOP))
        // Fenetre gratuite en cours : l'heure de fin se lit sur la carte, pas seulement sur la fiche.
        // La fiche ne describe que la carte sous le curseur : pendant le deplacement du curseur, elle
        // est trop loin des yeux pour savoir ou s'arrete la fenetre (demande de l'utilisateur 07/12).
        // Le label est centre en haut : le cadenas est a gauche, le « 18 » a droite, le numero en bas.
        val fenetre = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_ACCENT))
            textSize = 9f
            setPadding(dp(4), dp(1), dp(4), dp(1))
            visibility = View.GONE
        }
        logoBox.addView(fenetre, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        // Marque CANAL+ : ces chaines n'ont pas de cadenas (leur free_access du plan est le defaut
        // true) mais Free ne les licencie pas ici — mesure du 07/12 sur la 44 : licence refusee
        // `invalid_request` en 0,5 s. Le web de Free les ouvre dans un lecteur CANAL+ a part.
        // Ni cadenas (haut gauche) ni « 18 » (haut droite) ne pouvaient le dire : la puce se pose en
        // bas au centre, le seul coin libre du logo (numero en bas a droite, etoile en bas a gauche).
        val canalPlus = TextView(this).apply {
            text = "CANAL+"
            contentDescription = "flux CANAL+ : non licencie par ce lecteur"
            setTextColor(Color.parseColor("#FFD24A"))
            textSize = 9f
            setPadding(dp(4), dp(1), dp(4), dp(1))
            visibility = View.GONE
        }
        logoBox.addView(canalPlus, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        box.addView(logoBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        val nom = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 1)
        }
        box.addView(nom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        // L'emission en cours sous le nom, comme dans la grille de Free : la ligne est reservee
        // (minHeight) pour que toutes les cartes aient la meme hauteur, EPG connu ou non.
        val programme = TextView(this).apply {
            setTextColor(Color.parseColor(COLOR_TEXT_FAINT))
            textSize = 10f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            minHeight = dp(13)
            setPadding(0, 0, 0, 2)
        }
        box.addView(programme, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        // Barre de la couleur de la chaine : elle porte desormais l'avancement dans l'emission.
        val track = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val remplissage = View(this)
        track.addView(remplissage, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
        box.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        val holder = CarteHolder(box, logo, numero, etoile, cadenas, dixHuit, fenetre, canalPlus,
            nom, programme, track, remplissage)
        box.setOnFocusChangeListener { _, hasFocus ->
            box.background = cardBackground(hasFocus, holder.accent)
            box.scaleX = if (hasFocus) 1.06f else 1.0f
            box.scaleY = if (hasFocus) 1.06f else 1.0f
            // La carte du curseur grossit de 6 % et deborde donc sur ses voisines. Un RecyclerView
            // rend ses enfants dans l'ordre des index : sans Z, la carte d'apres peint par-dessus
            // et le contour du curseur est rogne des deux cotes (signale par l'utilisateur sur la
            // 1.6.0, ce que le ScrollView pagine ne montrait pas). translationZ est le moyen
            // officiel de passer une vue devant (celui de la Leanback library).
            box.translationZ = if (hasFocus) dp(6).toFloat() else 0f
            if (hasFocus) {
                val carte = holder.channel
                if (carte != null) {
                    focused = carte
                    describe(carte)
                    askProgram(carte)
                }
            }
        }
        // La carte est recyclee : c'est sa chaine du moment qui se lit au clic, jamais celle capturee
        // a la construction.
        box.setOnClickListener { holder.channel?.let { start(it) } }
        // OK maintenu sur la carte = favori. Mesure du 08/12 sur la RMT-TX100D : cette telecommande
        // n'envoie ni Menu (82) ni Etoile, donc les touches de FAVORITE_KEYS sont hors de portee et
        // le seul raccourci etait l'etoile de l'entete, hors de la grille. Android declenche
        // performLongClick() sur DPAD_CENTER des qu'un OnLongClickListener est pose, et annule le clic
        // simple : OK court lance la chaine, OK maintenu la met en favori.
        box.setOnLongClickListener {
            val carte = holder.channel
            if (carte == null) {
                false
            } else {
                relachementOKApuiLong = true
                dernierFavoriLong = SystemClock.uptimeMillis()
                holder.itemView.requestFocus()
                Log.i(TAG, "launcher: appui long sur la carte ${carte.number} : favori bascule, " +
                    "le relachement de OK ne lancera pas la lecture")
                toggleFavorite(carte)
            }
        }
        return holder
    }

    /** Habille une carte recyclee : contenu, badges et accent de la chaine de cet index. */
    private fun bindCarte(holder: CarteHolder, position: Int) {
        val channel = gridItems[position]
        val accent = try {
            Color.parseColor(channel.color)
        } catch (_: IllegalArgumentException) {
            Color.parseColor(COLOR_ACCENT)
        }
        holder.channel = channel
        holder.accent = accent
        // Le recyclage herite de la carte precedente : fond et grossissement repartent de zero.
        holder.box.background = cardBackground(holder.box.hasFocus(), accent)
        holder.box.scaleX = if (holder.box.hasFocus()) 1.06f else 1.0f
        holder.box.scaleY = if (holder.box.hasFocus()) 1.06f else 1.0f
        // Idem : une carte recyclee peut heriter du Z (donc de la place de rendu) de la precedente.
        holder.box.translationZ = if (holder.box.hasFocus()) dp(6).toFloat() else 0f
        holder.box.contentDescription = "${channel.number} ${channel.name}"

        ChannelLogos.apply(this, holder.logo, channel)
        holder.numero.text = channel.number.toString()
        // Color.parseColor attend AARRGGBB : ce fond est quasi opaque.
        holder.numero.background = rounded("#E60B0F14", 6, accent)

        val favori = channel.number in favorites
        holder.etoile.visibility = if (favori) View.VISIBLE else View.GONE
        if (favori) {
            holder.etoile.setTextColor(Color.parseColor(COLOR_ACCENT))
            holder.etoile.background = rounded("#E60B0F14", 6, accent)
        }

        val cadenas = locked(channel)
        holder.cadenas.visibility = if (cadenas) View.VISIBLE else View.GONE
        if (cadenas) {
            holder.cadenas.setImageResource(if (ServicePlan.fenetresDe(channel.oqee).isNotEmpty())
                R.drawable.ic_lock_open else R.drawable.ic_lock)
            holder.cadenas.contentDescription = if (ServicePlan.active(channel.oqee) != null)
                "fenetre gratuite en cours" else "abonnement requis"
        }

        holder.dixHuit.visibility = if (channel.adulte) View.VISIBLE else View.GONE
        if (channel.adulte) {
            holder.dixHuit.background = rounded("#E60B0F14", 6, Color.parseColor("#FF6B6B"))
        }

        // Marque CANAL+ seulement tant qu'aucune licence ne l'a ouverte pendant cette session :
        // une fenetre de promo qui licencierait la 44 ferait tomber la puce d'elle-meme.
        val horsPortee = ChannelAccess.canalNonLisible(channel)
        holder.canalPlus.visibility = if (horsPortee) View.VISIBLE else View.GONE
        if (horsPortee) {
            holder.canalPlus.background = rounded("#E60B0F14", 6, Color.parseColor("#FFD24A"))
        }

        val fenetre = ServicePlan.active(channel.oqee)
        holder.fenetre.visibility = if (fenetre != null) View.VISIBLE else View.GONE
        if (fenetre != null) {
            holder.fenetre.text = "\u2192 " + fenetre.jusquA()
            holder.fenetre.contentDescription = "fenetre gratuite jusqu'a " + fenetre.jusquA()
            holder.fenetre.background = rounded("#E60B0F14", 6, accent)
        }

        holder.nom.text = channel.name
        bindProgramme(holder, channel)
    }

    /** Emission en cours et avancement de la barre, depuis l'EPG deja en cache (sans reseau). */
    private fun bindProgramme(holder: CarteHolder, channel: ChannelData.Channel) {
        val schedule = schedules[channel.number]
        val current = schedule?.current
        val next = schedule?.next
        holder.programme.text = when {
            current != null -> current.title
            next != null -> "bientôt " + next.title
            else -> ""
        }
        val track = holder.track
        val fill = holder.remplissage
        val ratio = Epg.gridProgress(channel)
        if (track.width > 0) {
            fill.layoutParams = LinearLayout.LayoutParams((track.width * ratio).toInt(),
                ViewGroup.LayoutParams.MATCH_PARENT)
        } else {
            // Une carte qui n'a pas encore ete mesuree remplit sa barre au premier layout.
            track.post {
                fill.layoutParams = LinearLayout.LayoutParams((track.width * ratio).toInt(),
                    ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
    }

    /** Une carte de la grille : ses douze vues existent une fois, le bind ne fait que les remplir. */
    private inner class CarteHolder(
        val box: LinearLayout,
        val logo: ImageView,
        val numero: TextView,
        val etoile: TextView,
        val cadenas: ImageView,
        val dixHuit: TextView,
        val fenetre: TextView,
        val canalPlus: TextView,
        val nom: TextView,
        val programme: TextView,
        val track: LinearLayout,
        val remplissage: View
    ) : RecyclerView.ViewHolder(box) {
        /** Chaine portee par cette carte : le clic et le focus la relisent apres recyclage. */
        var channel: ChannelData.Channel? = null
        var accent: Int = Color.parseColor(COLOR_ACCENT)
    }

    /** Grille deroulante : une carte par numero de l'onglet retenu, recyclees par le systeme. */
    private inner class GrilleAdapter : RecyclerView.Adapter<CarteHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CarteHolder = createCarte()

        override fun onBindViewHolder(holder: CarteHolder, position: Int) = bindCarte(holder, position)

        override fun getItemCount(): Int = gridItems.size
    }

    /**
     * Chaine a cadenas : la regle est dans ChannelAccess (partagee avec le zapping du lecteur).
     * Le lanceur garde seulement les trois ensembles relus a chaque dessin de grille, pour que les
     * 690 cartes n'aillent pas frapper SyncStore une par une.
     */
    private fun locked(channel: ChannelData.Channel): Boolean =
        ChannelAccess.locked(channel, licenceBloquee, licenceAccordee)

    /**
     * Chaine que ce moteur ne peut pas lire : cadenas ferme OU flux CANAL+ hors de portee. Le
     * zapping de la grille ecarte les deux (demande du 07/12 au soir : de la 35, Prog + doit mener
     * a la 50 Disney Channel, pas a la 44 dont Free refuse la licence).
     */
    private fun nonLisible(channel: ChannelData.Channel): Boolean =
        ChannelAccess.nonLisible(channel, licenceBloquee, licenceAccordee)

    private fun cardBackground(focused: Boolean, accent: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(if (focused) COLOR_CARD_FOCUSED else COLOR_CARD))
            setCornerRadius(dp(8).toFloat())
            setStroke(dp(if (focused) 2 else 1), if (focused) accent else Color.parseColor("#2A3440"))
        }

    private fun rounded(fill: String, radiusDp: Int, stroke: Int): GradientDrawable =
        chip(fill, radiusDp, stroke, 1)

    /**
     * Pastille de controle (onglet du bandeau, etoile de l'entete) : l'epaisseur du trait est la
     * seconde maniere de dire « c'est ici qu'est le curseur », en plus de la couleur. Sur l'ecran
     * de la BRAVIA, vu de canape, un trait de 1 dp ne se voit pas (mesure utilisateur du 07/12 :
     * impossible de savoir quel onglet est vise pendant le deplacement).
     */
    private fun chip(fill: String, radiusDp: Int, stroke: Int, strokeWidthDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            setCornerRadius(dp(radiusDp).toFloat())
            setStroke(dp(strokeWidthDp), stroke)
        }

    private fun describe(channel: ChannelData.Channel?, resumed: Boolean = false) {
        if (channel == null) {
            title.text = "Aucune chaine"
            info.text = ""
            program.text = ""
            return
        }
        title.text = "${channel.number} · ${channel.name}"
        // Une seule ligne lisible a l'ecran : l'identifiant de manifeste reste dans le journal
        // (start() journalise describe()) et dans le bandeau de mesure du lecteur.
        // Chaque morceau est parenthese : sans cela le `else` d'un `if` avale toute la suite de la
        // concatenation (mesure 07/12 20:15 sur la capture : sur la chaine reprise, la fiche
        // s'arretait a « derniere chaine lue » et perdait le raccourci favori, le cadenas et la
        // region).
        info.text = (ChannelData.CATEGORIES.firstOrNull { it.id == channel.category }?.label
            ?: channel.category) + " · reglage synchro ${SyncStore.offsetOf(this, channel)} ms" +
            (if (resumed) " · derniere chaine lue (OK pour reprendre)" else "") +
            (if (channel.number in favorites) " · \u2605 favori (OK maintenu pour retirer)"
            else " · OK maintenu : ajouter aux favoris") +
            accessHint(channel) + regionHint(channel)
        // L'etoile de l'entete suit la chaine sous le curseur (et le favori qui vient de basculer).
        drawFavoriteButton()
    }

    /** Ce que la fiche doit aux drapeaux d'acces : cadenas, fenetre gratuite, 18 du plan. */
    private fun accessHint(channel: ChannelData.Channel): String {
        val fenetre = ServicePlan.active(channel.oqee)
        val access = when {
            // La fenetre passe avant le cadenas : c'est ce qui permet vraiment de lire la chaine.
            fenetre != null -> " \u00b7 fenetre gratuite jusqu'a ${fenetre.jusquA()}"
            locked(channel) -> if (AccountRights.isLocked(channel))
                " \u00b7 cadenas Free : abonnement requis"
            else
                " \u00b7 cadenas : Free refuse la licence de cette chaine"
            AccountRights.inclus(channel) -> " \u00b7 incluse dans les droits de ton compte"
            else -> ""
        }
        val canal = if (ChannelAccess.canalNonLisible(channel))
            " \u00b7 flux CANAL+ : Free ne licencie pas cette chaine ici (Prog +/- la saute)"
        else ""
        val promo = if (fenetre == null) {
            val attendues = ServicePlan.fenetresDe(channel.oqee)
            if (attendues.isEmpty()) "" else " \u00b7 fenetre gratuite ${attendues.first().plage()}"
        } else ""
        return access + canal + promo + if (channel.adulte) " \u00b7 contenu pour adultes" else ""
    }

    /** Ce que la fiche doit a un numero regional (mesure : 3 France 3) : region retenue et issue. */
    private fun regionHint(channel: ChannelData.Channel): String {
        if (ChannelMap.regionsOf(channel.number).isEmpty()) {
            return ""
        }
        val base = ChannelData.CHANNELS.firstOrNull { it.number == channel.number }?.name
            ?: channel.name
        val chosen = ChannelMap.chosenRegion(this)
        return if (chosen != null && chosen.number == channel.number) {
            " · région " + chosen.name.removePrefix(base).trim().ifEmpty { chosen.code } +
                " (Info pour changer)"
        } else {
            " · flux national · Info : choisir la région"
        }
    }

    /**
     * Programmation de la grille en un seul appel (Epg.requestGrid -> /epg/all) : une requete
     * pour toute la grille, pas une par carte. Le resultat arrive sur le fil principal ; la barre est
     * ensuite recalee chaque minute sans rappel reseau (cache Epg).
     */
    private fun refreshGridPrograms() {
        applyGridPrograms()
        Epg.requestGrid(channels) { result ->
            if (!isFinishing) {
                schedules = result
                applyGridPrograms()
            }
            scheduleGridRefresh()
        }
    }

    private val gridRefresh = object : Runnable {
        override fun run() {
            refreshGridPrograms()
        }
    }

    private fun scheduleGridRefresh() {
        gridHandler.removeCallbacks(gridRefresh)
        gridHandler.postDelayed(gridRefresh, GRID_REFRESH_MS)
    }

    /** Poser le titre et l'avancement connus sur les cartes a l'ecran (sans appel reseau). */
    private fun applyGridPrograms() {
        if (pickerFor != null) {
            return
        }
        val recycler = gridRecycler ?: return
        for (index in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(index)) as? CarteHolder
            val channel = holder?.channel
            if (holder != null && channel != null) {
                bindProgramme(holder, channel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Le direct a peut-etre livre une preuve d'acces, et les droits du compte peuvent etre
        // arrives pendant la lecture : la grille est redessinee seulement si cela change un cadenas.
        if (AccountRights.doitRafraichir()) {
            AccountRights.refresh("retour a la grille")
        }
        if (SyncStore.licenceBloquee(this) != licenceBloquee ||
            SyncStore.licenceOk(this) != licenceAccordee ||
            AccountRights.connu != droitsDessines
        ) {
            render(focused?.number ?: resume?.number ?: 0)
        }
        refreshGridPrograms()
        // Mesure 07/12, redoitee le 08/12 avec la RecyclerView de 1.6.0 : au retour du lecteur, la
        // grille est encore affichee mais plus rien n'a le focus (le dump montre la RecyclerView
        // comme noeud focus) : la premiere fleche montait donc dans les onglets au lieu de bouger
        // le curseur sur les cartes.
        val target = focused ?: resume
        if (target != null && !focusCard(target)) {
            describe(target)
        }
    }

    override fun onPause() {
        gridHandler.removeCallbacks(gridRefresh)
        super.onPause()
    }

    /**
     * Programme en cours et programme suivant (EPG public) : la fiche d'une chaine, comme dans
     * l'application Free. Les titres arrivent quand ils arrivent : demarrer le direct ne les
     * attend jamais.
     */
    private fun askProgram(channel: ChannelData.Channel) {
        Epg.requestPair(channel) { current, next ->
            if (focused?.number != channel.number || isFinishing) {
                return@requestPair
            }
            val parts = ArrayList<String>()
            if (current != null) {
                parts += "en cours : ${current.title}  (${current.hours()})"
            }
            if (next != null) {
                parts += "bientot : ${next.title}  (${next.hours()})"
            }
            program.text = parts.joinToString("   ·   ")
        }
    }

    /** Numero tape a la telecommande : comme un zapping telecommande. */
    private fun onDigit(digit: Int) {
        val now = SystemClock.uptimeMillis()
        typed = if (now - typedAt > DIGIT_WINDOW_MS) digit.toString() else typed + digit
        typedAt = now
        val matches = ChannelMap.typedMatches(channels, typed)
        val exact = matches.firstOrNull { it.number.toString() == typed }
        val target = exact ?: matches.firstOrNull()
        if (target == null) {
            program.text = "Aucune chaine en « $typed »"
            return
        }
        describe(target)
        focused = target
        // Le numero tape peut viser une chaine hors de l'onglet affiche (le plan en compte 690,
        // etrangere et adulte n'ont pas d'onglet) : on revient a « Toutes les chaines » pour que
        // le curseur suive la numeration, plutot que de laisser la grille sans curseur.
        if (gridItems.none { it.number == target.number }) {
            selectTab(TAB_ALL)
        }
        focusCard(target)
        digitHandler.removeCallbacks(commitDigit)
        if (matches.size == 1 && exact != null) {
            start(target)
        } else {
            digitHandler.postDelayed(commitDigit, DIGIT_WINDOW_MS)
        }
    }

    /** Fin de saisie : le numero tape est verrouille, meme s'il laissait plusieurs choix. */
    private val commitDigit = object : Runnable {
        override fun run() {
            val digits = typed
            typed = ""
            if (digits.isEmpty()) {
                return
            }
            val target = ChannelMap.typedMatches(channels, digits)
                .firstOrNull { it.number.toString() == digits }
            if (target == null) {
                program.text = "Aucune chaine en « $digits »"
                return
            }
            Log.i(TAG, "launcher: numero $digits verrouille -> ${target.describe()}")
            start(target)
        }
    }

    /**
     * Porte d'entree de la lecture. Une chaine que le plan marque `adult` reclame le code
     * parental : la fenetre s'ouvre avant meme de tenter une licence (mesure 801 du 07/12).
     * Une seule demande par session d'application : le jeton recu de Free reste en place
     * jusqu'a la fermeture, les chaines suivantes ne le redemandent pas.
     */
    private fun start(channel: ChannelData.Channel) {
        if (channel.adulte && !ParentalAccess.unlocked()) {
            Log.i(TAG, "launcher: ${channel.describe()} reclame le code parental : saisie proposee")
            pendingAdult = channel
            startActivityForResult(
                Intent(this, ParentalCodeActivity::class.java)
                    .putExtra(ParentalCodeActivity.EXTRA_CHANNEL,
                        channel.number.toString() + " " + channel.name), requestParentalCode)
            return
        }
        launch(channel)
    }

    /** Demarrage reel du lecteur, une fois plus rien devant (code parental obtenu, etc.). */
    private fun launch(channel: ChannelData.Channel) {
        val depuis = SystemClock.uptimeMillis() - dernierFavoriLong
        if (depuis in 0..FAVORI_LONG_GUARD_MS) {
            Log.i(TAG, "launcher: lecture de ${channel.describe()} refusee : un favori vient d'etre " +
                "bascule par appui long il y a $depuis ms (le geste ne doit jamais lire une chaine)")
            return
        }
        Log.i(TAG, "launcher: lecture ${channel.describe()}")
        val intent = Intent(this, NativePlayerActivity::class.java).apply {
            putExtra(NativePlayerActivity.EXTRA_CHANNEL, channel.direct)
            putExtra(NativePlayerActivity.EXTRA_LIVE, true)
            putExtra(NativePlayerActivity.EXTRA_ANNEXB, true)
            putExtra(NativePlayerActivity.EXTRA_CSD, "startcodes")
            putExtra(NativePlayerActivity.EXTRA_CODEC, "OMX.MTK.VIDEO.DECODER.AVC.secure")
            putExtra(NativePlayerActivity.EXTRA_MAX_HEIGHT, 720)
            putExtra(NativePlayerActivity.EXTRA_SEGMENTS, 4)
            // Aucune limite de duree : la licence est renouvelee pendant le direct et le cycle ne
            // s'arrete que si le flux tarit (relance manifeste + licence, « direct termine, relance
            // dans 2 s ») ou si l'ecran le demande. La limite de 3 h qui precedait tombait parfois
            // en pleine emission pour rien : mesure 2 h, 24 renouvellements de licence, 0 refus.
            // L'ecran est entier pour regarder : Info ramene le bandeau de mesure, Menu le mode
            // de synchro. Le banc (fluidite.sh) le reclame explicitement quand il mesure.
            putExtra(NativePlayerActivity.EXTRA_HUD, false)
        }
        startActivity(intent)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != requestParentalCode) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val pending = pendingAdult
        pendingAdult = null
        if (pending == null) {
            return
        }
        if (resultCode == RESULT_OK) {
            Log.i(TAG, "launcher: deverrouillage parental en place, lecture de ${pending.describe()}")
            launch(pending)
        } else {
            Log.i(TAG, "launcher: code parental non saisi : ${pending.describe()} reste fermee")
            program.text = ParentalCodeActivity.REFUS_SANS_SAISIE
        }
    }

    /**
     * Bascule le favori : par la touche (Menu/Etoile), par le bouton etoile de l'entete, ou par
     * l'appui long sur OK, ou la carte visee est connue d'avance.
     * La grille est reconstruite (la section Favoris apparait ou disparait) en gardant la meme
     * carte sous le curseur : le telecommande n'a pas a retrouver son chemin.
     */
    private fun toggleFavorite(visee: ChannelData.Channel? = null): Boolean {
        val target = visee ?: focused ?: resume ?: return false
        val added = SyncStore.toggleFavorite(this, target)
        render(target.number)
        describe(target)
        program.text = if (added) "${target.number} ajoute aux favoris"
            else "${target.number} retire des favoris"
        return true
    }

    /**
     * Prog + / Prog - a la telecommande : la chaine suivante ou precedente dans l'ordre des
     * numeros passe sous le curseur, sans lancer la lecture (le lecteur, lui, zappe vraiment).
     * Les chaines non lisibles sont sautees (demande du 07/12) : zapper, c'est passer d'une chaine
     * regardable a la suivante. Un cadenas OUVERT (fenetre gratuite) n'est pas ferme, donc il ne se
     * saute pas ; les flux CANAL+ (44-49) se sautent, eux. La regle des preuves est ChannelAccess.
     */
    private fun moveFocus(delta: Int): Boolean {
        // Dans la grille, Prog +/- parcourt l'onglet retenu (le lecteur, lui, zappe dans toute la
        // table : voir ChannelMap.zapOf, meme fonction aux deux endroits).
        val zap = ChannelMap.zapOf(gridItems, focused, delta, ::nonLisible) ?: return false
        val target = zap.target
        if (zap.sautees > 0) {
            Log.i(TAG, "launcher: Prog " + (if (delta > 0) "+" else "-") + " " + zap.sautees +
                " chaines non lisibles sautees (cadenas ferme ou flux CANAL+) -> " +
                target.describe())
        }
        // La chaine peut etre hors ecran : la grille la fait defiler et y pose le curseur.
        if (!focusCard(target)) {
            focused = target
            describe(target)
            askProgram(target)
        }
        return true
    }

    /**
     * Ouverture du choix de region d'un numero regional : par Info, ou en maintenant OK sur la
     * carte. Les telecommandes de BRAVIA n'ont pas toutes une touche dediee, d'ou les deux chemins.
     */
    private fun openRegionPicker(channel: ChannelData.Channel?): Boolean {
        val target = channel ?: return false
        if (ChannelMap.regionsOf(target.number).isEmpty()) {
            Log.i(TAG, "launcher: aucune region attachee a la chaine ${target.number}")
            return false
        }
        pickerFor = target
        Log.i(TAG, "launcher: choix de region demande pour la chaine ${target.number} " +
            "(${ChannelMap.regionsOf(target.number).size} regions)")
        render(target.number)
        return true
    }

    private fun closeRegionPicker() {
        val number = focused?.number ?: pickerFor?.number ?: 0
        pickerFor = null
        render(number)
    }

    /**
     * Liste des regions : une rangee par region, parcourable aux fleches, OK pour retenir,
     * Retour pour refermer. Le flux national du groupe est propose en premier : c'est le reglage
     * par defaut, celui du plan de service, et il garde le numero 3.
     */
    private fun renderRegionPicker(group: ChannelData.Channel) {
        val base = ChannelData.CHANNELS.firstOrNull { it.number == group.number }?.name ?: group.name
        val chosen = SyncStore.regionOf(this)
        val rows = ArrayList<Pair<String?, String>>().apply {
            add(null to "$base · flux national")
            for (region in ChannelMap.regionsOf(group.number)) {
                add(region.code to region.name)
            }
        }
        title.text = "${group.number} · $base : région"
        info.text = "La region retenue remplace le flux national a la lecture, au zapping et aux " +
            "numeros tapes : le numero ${group.number} reste le numero ${group.number}."
        program.text = ""

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((code, label) in rows) {
            val row = TextView(this).apply {
                text = label + if (code == chosen) "  \u2713" else ""
                setTextColor(Color.parseColor(if (code == chosen) COLOR_ACCENT else COLOR_TEXT))
                textSize = 16f
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = rounded(COLOR_CARD, 6, Color.parseColor(COLOR_TEXT_FAINT))
            }
            row.setOnFocusChangeListener { _, hasFocus ->
                row.background = rounded(if (hasFocus) COLOR_CARD_FOCUSED else COLOR_CARD, 6,
                    Color.parseColor(if (hasFocus) COLOR_ACCENT else COLOR_TEXT_FAINT))
            }
            row.setOnClickListener { chooseRegion(group, code) }
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
            pickerCards.add(row)
            pickerCodes.add(code)
        }
        val scroller = ScrollView(this)
        scroller.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(TextView(this).apply {
            text = "Fleches : choisir    OK : valider    Retour : fermer"
            setTextColor(Color.parseColor(COLOR_TEXT_FAINT))
            textSize = 13f
            setPadding(0, dp(8), 0, 0)
        })
        pickerCodes.indexOfFirst { it == chosen }.coerceAtLeast(0).let { pickerCards[it].requestFocus() }
    }

    /** La region est retenue, la grille revient avec la chaine regionale a la meme place. */
    private fun chooseRegion(group: ChannelData.Channel, code: String?) {
        SyncStore.saveRegion(this, code)
        pickerFor = null
        channels = ChannelMap.listedChannels(this)
        render(group.number)
        val shown = channels.firstOrNull { it.number == group.number }
        focused = shown
        describe(shown)
        program.text = if (code == null) "${group.name} : flux national retenu"
            else "${group.name} : region $code retenue"
    }

    /**
     * Touches pendant la liste des regions. Une pression repetee (OK maintenu, qui a justement
     * ouvert la liste) ne valide rien : sinon la premiere region serait retenue sans le vouloir.
     */
    private fun onRegionKey(keyCode: Int, event: KeyEvent, group: ChannelData.Channel): Boolean {
        val size = pickerCards.size
        if (size == 0) {
            return false
        }
        val index = pickerCards.indexOfFirst { it.hasFocus() }.let { if (it < 0) 0 else it }
        val step = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -1
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> 1
            else -> 0
        }
        return when {
            step != 0 -> {
                pickerCards[(index + step + size) % size].requestFocus()
                true
            }
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER -> {
                if (event.repeatCount >= 1) {
                    true
                } else {
                    chooseRegion(group, pickerCodes[index])
                    true
                }
            }
            keyCode == KeyEvent.KEYCODE_BACK -> {
                closeRegionPicker()
                true
            }
            else -> true
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(),
            resources.displayMetrics).toInt()

    /**
     * Un cran avant l'arbre de vues : c'est le seul endroit ou le lanceur peut pecher le
     * relachement de OK declenche par un appui long deja traite (voir `relachementOKApuiLong`).
     * Rien d'autre n'est touche — tout le reste suit le chemin habituel.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val center = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER
        if (center) {
            Log.d(TAG, "launcher: OK ${actionLabel(event.action)} " +
                "count=${event.repeatCount} long=${event.isLongPress()} " +
                "focus=${currentFocus?.javaClass?.simpleName}")
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                // Un appui neuf efface la dette du geste precedent : sans ca, un OK normal aurait
                // pu etre avale par le filtre du relachement.
                relachementOKApuiLong = false
            }
        }
        if (center && event.action == KeyEvent.ACTION_UP && relachementOKApuiLong) {
            relachementOKApuiLong = false
            // La carte est restee « enfoncee » côté vue : sans ce remise a zero, son contour
            // d'appui resterait affiche apres le favori.
            currentFocus?.isPressed = false
            Log.d(TAG, "launcher: relachement de OK consomme (appui long deja traite)")
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.onKeyDown(keyCode, event)
        }
        val picker = pickerFor
        if (picker != null) {
            return onRegionKey(keyCode, event, picker)
        }
        val digit = keyCode - KeyEvent.KEYCODE_0
        if (digit in 0..9) {
            onDigit(digit)
            return true
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // Repli quand le curseur n'est pas sur une carte (les cartes gerent elles-memes
                // OK et OK maintenu, voir createCarte) : OK simple lit, OK maintenu ouvre la liste
                // des regions d'un numero regional. Un OK REPETE ne lance jamais la lecture :
                // mesuré 08/12, chaque repetition qui arrivait ici appelait start() — ce qui
                // expliquait les chaines demarrees en fin d'appui long.
                if (event.repeatCount >= 1) {
                    if (openRegionPicker(focused)) {
                        true
                    } else {
                        Log.d(TAG, "launcher: OK repete (count ${event.repeatCount}) ignore")
                        true
                    }
                } else {
                    val target = focused ?: channels.firstOrNull()
                    if (target != null) {
                        start(target)
                        true
                    } else {
                        super.onKeyDown(keyCode, event)
                    }
                }
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> moveFocus(1)
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> moveFocus(-1)
            // Sur les BRAVIA la meme touche physique s'appelle « Info » ou « Help » selon le modele
            // (mesure dans /system/usr/keylayout/SONY_TV_REMOTE.kl : INFO et HELP sont toutes deux
            // declarees). Les deux ouvrent le selecteur de region.
            // Mesure sur la telecommande reelle (RMT-TX100D) : la touche « ? » livre
            // KEYCODE_TV_TELETEXT (233, scan 388), ni Info ni Menu n'est declaree par la TV.
            // Elle sert donc de touche « details » : le selecteur de region.
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_HELP, KeyEvent.KEYCODE_TV_TELETEXT -> {
                if (openRegionPicker(focused)) {
                    true
                } else {
                    Log.i(TAG, "launcher: Info sans numero regional sous le curseur")
                    false
                }
            }
            in FAVORITE_KEYS -> toggleFavorite()
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                // Descente : la rangee du dessus est directement au-dessus, le systeme la trouve.
                // Montee depuis la premiere rangee : c'est l'onglet RETENU qui est vise, pas son
                // voisin de geometrie (voir focusActiveTab). Sinon la fleche reste au systeme.
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && focusActiveTab()) {
                    true
                } else {
                    Log.d(TAG, "launcher: flèche ${KeyEvent.keyCodeToString(keyCode)} (focus)")
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT -> {
                // Balayage continu, comme l'application Free : au bout d'une rangee la fleche
                // passe a la rangee suivante (a droite) ou precedente (a gauche), dans l'ordre des
                // numeros. Le systeme de focus ne sait pas le faire et la telecommande n'a ni
                // molette ni touche de page : sans ca, impossible de parcourir les 690 numeros.
                val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                if (wrapGridFocus(delta)) {
                    true
                } else {
                    Log.d(TAG, "launcher: flèche ${KeyEvent.keyCodeToString(keyCode)} (focus)")
                    super.onKeyDown(keyCode, event)
                }
            }
            // Touche mesuree sur la RMT-TX100D : KEYCODE_ESCAPE (111, scan 1) arrive en plus de
            // Retour (4, scan 158) : meme role, sortir de la grille (ou de la liste des regions).
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                Log.i(TAG, "launcher: sortie demandee")
                finishAffinity()
                true
            }
            else -> {
                // Ce que la telecommande envoie vraiment : la liste sert a cabler les touches
                // utiles sur le modele de l'utilisateur au lieu de les deviner.
                Log.i(TAG, "launcher: touche ${KeyEvent.keyCodeToString(keyCode)} " +
                    "non utilisee (code $keyCode, scan ${event.scanCode}, source ${event.source})")
                super.onKeyDown(keyCode, event)
            }
        }
    }

}
