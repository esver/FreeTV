import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "local.freetvwebview"
    compileSdk = 34

    defaultConfig {
        applicationId = "local.freetvwebview"
        minSdk = 24            // Android 7.0 (votre Sony Bravia)
        targetSdk = 34
        // 1.0 est archivee (etiquette git « 1.0 », IA/releases/freetv-1.0.apk) : ce depot
        // continue au-dessus. La 1.0 s'installe alors par-dessus avec « adb install -r -d ».
        // 1.4-cible (versionCode 108, etiquette git « 1.4-cible », IA/releases/freetv-1.4-cible.apk)
        // est l'image posee sur la TV : reglage a l'oreille tenu 2/2 le 07/11 09:37. 1.4 =
        // 1.3.2 + le nettoyage de maintenablete du 06/11 + A1 (la piste audio se vide par
        // pause/flush/flush/play, comme Kodi) + la loi d'asservissement amortie (lissage 3
        // mesures, deux confirmations, gain 60 %, plafond 20 ms/s).
        // 1.4.1-mesure (109) : mesure du contenu vraiment pose sur la sortie audio — la tete de
        // lecture avance meme quand la pompe n'a rien a offrir — plus un filet qui vide la
        // piste au-dela de 1,5 s de matiere en retard. A valider sur un journal avant de la
        // considerer comme la nouvelle cible. Rollback :
        //   adb -s 192.168.0.28:5555 install -r IA/releases/freetv-1.4-cible.apk
        // (APK debug signes avec le meme keystore : un versionCode plus bas s'installe
        // par-dessus et les reglages de synchro par chaine sont conserves).
        // 1.4.1-mesure (109) : compteurs de contenu audio, posee le 07/11 sans etre jugee.
        // 1.4.2-rythme (110) : le producteur du direct est cale sur l'horloge du flux (il
        // debitait a l'aise de sa propre boucle et derivait de +/-10 ms par seconde, d'ou un
        // creneau saute toutes les 4 a 8 min et le son qui decroche). Cause mesuree le 05/12,
        // logs/tv-ecoute-drift-1316.log. Rollback : install -r IA/releases/freetv-1.4-cible.apk.
        // 1.4.3-tampon (112) : piste audio d'une seconde (100 ms jusque-la), priorite AUDIO
        // pour le thread de pompage et mesure de la marge de file : les sous-alimentations
        // de la piste etaient la cause du son qui lache apres 2-3 h.
        // 1.4.4-glissement (113) : quand le son lache une fraction de seconde, l'image est
        // retardee du meme montant (latence consentie) au lieu de jeter du son ou de vider la
        // piste : la remise a l'heure ne doit plus s'entendre ni se voir.
        // 1.4.5-image (115) : l'asservissement ne touche plus jamais le son. Le glissement est
        // desormais signe (l'image peut aussi bien etre retardee qu'avancee), consigne par la
        // loi et pose par paliers de 100 ms/s dans la pompe image ; les mesures de phase sont
        // prises sur l'image reellement affichee (le 1.4.4 soldait le glissement deux fois, la
        // boucle ne voyait pas l'effet de sa manoeuvre et rattrapait a coups de silence : 393 ms
        // de trous de son en 20 s de direct, TF1 pid 12627 a 14:47).
        // 1.4.6-coussin (116) : le producteur du direct cale sur la matiere qu'il a deja en
        // main (3 creneaux d'avance, comme le bufferingGoal 10 s du lecteur web) au lieu de
        // telecharger a l'instant ou la pompe en a besoin, et le lot garde pour trouver l'en-tete
        // du son n'est plus rejoue quand il a plusieurs minutes de retard. Cause mesuree le 05/12
        // apres-midi (TF1 pid 15706, logs/tv-ecoute-soir-1536.log) : file audio a zero toutes les
        // 2 min 40 (« file du audio vide »), essai casse apres 3 s d'attente, lot de reglage
        // rejoue avec 163 s de retard -> 3 157 ms de son jetes puis amorce differee de 7,6 s.
        // Deux trous de ce type en 5 min = le « son a 8 secondes d'avance » signale. Aucun
        // asservissement ne le voyait (les bases de mesure repartent a zero apres un trou) :
        // MediaClock consigne desormais le contenu passe sans etre joue (alerte des 250 ms).
        // 1.4.7-sans-coupure (117) : le filet qui vide l'AudioTrack ne joue plus sur le seul
        // retard a l'heure du direct, mais sur le labial (ce que l'oeil juge) et seulement quand
        // l'image n'a plus de jeu dans le sens utile. Mesure TF1 du 05/12 a 16:03:24 (pid 15706) :
        // son -624 ms derriere l'heure du direct alors que le labial n'etait que de -183 ms ->
        // piste videe (le son est coupe), puis « plus d'echantillon arrive apres 101 tentatives »,
        // nouvelle piste et 7,6 s de silence. C'etait le moteur des trous periodiques (15 fois en
        // 39 min), pas une erreur d'horloge. L'avance consentie a l'image passe de 600 ms a
        // 2 500 ms : a 16:44:29 (1.4.6, pid 17594) la consigne etait bloquee a -600 ms avec une
        // file video a 6 400 ms et un labial reste a +633 ms, l'asservissement refusait sa propre
        // correction. Chaque videage de piste est desormais compte (« pistes-videes=N »).
        // 1.4.8-amorce (118) : le candidat csd-0 mesure sur le flux est essaye AVANT celui
        // declare par l'en-tete esds. TF1 pid 20073 a 17:50:59 (1.4.7) : esds annonce 24 000 Hz,
        // le decodeur reste muet 3 s, 6 357 ms de son sont jetes, et l'amorce suivante repart
        // 3,1 s plus tard — c'est la fenetre de desynchronisation de ~15 s que l'utilisateur a
        // vue au demarrage. Avec le candidat mesure (3840u -> HE-AAC 48 kHz) en tete, le premier
        // essai est le bon.
        // 1.4.9-version (119) : retour a l'ordre des candidats csd-0 de 1.4.7 (le candidat
        // mesure place en tete echoue en realite : au moment de l'amorce le lot de calage a
        // deja 3,4 s de retard, le decodeur ne recoit aucune entree et rend « muet » apres 3 s,
        // puis l'essai suivant tourne 49 s avec un reglage AAC-LC 24 kHz qui sort du 48 kHz —
        // le son partait de travers, meme apres un zapping : mesure 1.4.8 du 05/12 a 17:59:25).
        // Ajout : le numero de version est affiche en bas a gauche de l'ecran de chargement.
        // 1.5.0-sans-seche (120) : le producteur du direct ne doit jamais laisser la
        // reserve de la pompe se vider. Cause racine des desynchos « il faut zapper pour »
        // resynchroniser (TF1/M6 apres 2-3 h de visionnage) : le producteur attend l'échéance
        // calculée du créneau au lieu de le télécharger dès qu’il est publié, la file audio
        // tombe à zéro, la piste audio de 1 s se vide, et le son part à la dérive de 70 ms par
        // seconde (-3 353 ms en 50 s) sans que la phase le voie (l’heure du direct et la tête
        // de lecture avancent ensemble). Mesure pid 20850 du 05/12 18:02:44 -> 18:03:34 :
        // « file du audio vide », image bloquée à son plafond de glissement de 2 500 ms, filet
        // qui vide la piste, 30 s de son à l’envers. Sous la cible de réserve, le sommeil est
        // plafonné à l’attente du prochain manifeste (700 ms) : la réserve remonte à 2-3 créneaux
        // (6-9 s) au lieu de vivre à zéro.
        // 1.5.1-amorce (121) : les 3 secondes d'image sans voix a chaque ouverture de
        // chaine. Ni le candidat de reglage ni le decodeur ne sont en cause : l'ancre est
        // posee a l'heure du direct alors que 5 fragments audio sont charges d'avance, la
        // tete de file a donc 3 113 ms de retard, et la pompe franchissait ces echantillons
        // perimes un par tour en dormant 20 ms dans l'attente de sortie. 141 tours = 2,92 s
        // pour 6 016 ms de contenu (mesure 1.5.0 pid 23201, 18:38:44.810 -> 18:38:47.733 ;
        // defaut de depart median +2,79 s sur 2 cycles, IA/tools/amorce.py). Un echantillon
        // vaut 42,67 ms : le meme retard absorbe en 77 echantillons coute 0,15 s avec
        // l'attente abaissee a 1 ms pendant les phases de rattrapage. Les gardes d'essai
        // (decodeur muet, entree refusee) passent en duree (4 s) et non plus en nombre de
        // tours : 150 tours ne valaient plus 3 s mais 0,15 s, le reglage gagnant aurait ete
        // jete avant sa premiere sortie (lecon de la 1.4.8).
        // 1.5.2-grille (122) : toutes les chaines du plan de service sont embarquees, et non
        // plus les seuls numeros <= 90. Mesure du 07/12 sur le plan du jour (800 entrees,
        // 947 canaux) : 690 numeros portent un vrai flux de direct (jusqu'au 1993), dont 641 a
        // trois ou quatre chiffres. 21 flux sont annonces a deux numeros (AB1 au 52 et au 136) :
        // la table suit le plan et embarque les deux, la resolution par identifiant de manifeste
        // garde le plus petit numero. Les entrees `vod`, `fast`, `mosaic` et `test_*` restent
        // dehors : soit aucun flux dash, soit un manifeste vide (mesure : flux 1613 Free Cine et
        // 1454 Prime Video repondent 200 avec un corps nul). La grille du lanceur est donc pagee
        // (48 cartes par ecran) : 690 vues a l'ecran ne tiennent pas sur la BRAVIA 2015.
        // Porte aussi la 1.5.1 (amorce de chaine) : jamais posee sur la TV, jamais bancsee.
        // 1.5.3-onglets (123) : le lanceur copie l'affichage de l'application officielle. Mesure
        // dans les ressources de l'APK TV (`ChromecastHD/base.apk`, net.oqee.androidtv.store) :
        // fragment_channels_main.xml = une barre d'onglets (NavigationLine) au-dessus d'un
        // ViewPager2 ; fragment_channels.xml = une grille verticale qui defile en continu ;
        // channel_item.xml = carte de 198x180 dp, numero en bas a droite du logo, titre deux lignes
        // sous le logo, ligne d'emission sous le titre, anneau d'avancement. Les chaines de
        // l'APK donnent les onglets : « Toutes les chaines » (« Tout » en court), « Favoris »,
        // « Chaines incluses » ; le JS de tv.free.fr ajoute les categories du plan dont
        // `order_in_channel_tab >= 0` triees par ce rang. Le plan du 07/12 en pose huit (cinema 1,
        // sport 2, entertainment 3, kids 4, news 5, vod 6, music 7, local 8) et laisse a -1
        // generaliste, etrangere, adulte, premium, mosaic : pas d'onglet chez Free, done plus
        // d'onglet ici. L'onglet « Toutes les chaines » (690 numeros tries par numero) devient le
        // premier et le seul chemin vers ces numeros-la ; Prog +/- parcourt l'onglet retenu, et un
        // numero tape hors de l'onglet fait basculer sur « Toutes les chaines ». La pagination
        // (48 cartes) reste : le VerticalGridView de l'APK officiel ne peut pas exister ici.
        // 1.5.4-cadenas (124) : le lanceur pose un cadenas sur les numeros que le plan de service
        // annonce hors acces libre (398 sur 690, `free_access: false`), comme le `LockCorner` de
        // l'application Free, plus un repere « 18 » pour les 27 numeros `adult: true`. Le cadenas
        // est une indication, pas une preuve : la licence Widevine accordee a Love Nature (555,
        // marque payant) est memorisee et le leve. Cote lecteur, la licence refusee par Free
        // (`need_subscription` mesure sur OCS 162) et labsence de piste H.264 (Stingray Festival
        // 4K au 776, HEVC 3840x2160 seul) arretent la boucle de relance et expliquent l'ecran.
        // Reprend aussi les deux correctifs du banc 1.5.3 : largeur egale des deux rangees
        // d'onglets et focus repose sur la carte de la chaine en cours au retour du lecteur.
        // 1.5.5-parental (125) : le code parental Free (mesure 07/12 : la 801 Playboy TV est
        // `adult: true` dans le plan et sa licence tombe `need_parental_code`) est change contre
        // le jeton `X-Fbx-Cat-5-Token` via POST api.oqee.net/api/v1/user/cat5_token, puis porte
        // desormais sur TOUTES les requetes natives (manifeste, licence) grace a
        // SessionBridge.requestHeaders(). Ni le code ni le jeton ne quittent la memoire.
        // 1.5.6-parental (126) : deux bugs mesures sur la 801 le 07/12 18:01. (1) L'appel
        // ParentalAccess.unlock() etait ecrit en texte brut dans le log ("$ { ... }") : l'echange
        // du code contre le jeton ne s'executait donc JAMAIS. (2) La page qui reclame le code
        // parental ne declenche aucune requete de licence : aucune tete n'etait captee
        // (entetes=0 pendant 40 essais) et la licence native partait sans Authorization
        // (refus « unauthorized » au lieu de « need_parental_code »). Desormais, apres 6 essais
        // sans la moindre tete, la session est chauffee sur une chaine en clair — les tetes sont
        // les memes pour toutes les chaines (mesure identique en mode lanceur).
        // 1.5.7-code-ecran (127) : le code parental se saisit ENFIN a la telecommande. Le banc
        // le passait par adb (--es parentalcode), ce qui ne sert a rien devant la TV. Le lecteur
        // qui recoit `need_parental_code` ouvre desormais ParentalCodeActivity (4 cases,
        // validation des la quatrieme touche, pavillon navigable au curseur en secours) puis
        // repart sur la meme chaine avec le jeton ; le lanceur le demande avant meme de lire une
        // chaine `adult`. Une seule demande par session : le jeton vit dans SessionBridge jusqu'a
        // la fermeture de l'application. Un refus `need_parental_code` ne pose plus de cadenas
        // « abonnement requis » (c'est un code, pas un abonnement).
        // 1.5.8-promos (128) : les fenetres gratuites du plan (jeton X-Fbx-Promo-Token) sont
        // lues a chaud dans api/v7/service_plan (plan public, jetons resignes a chaque lecture :
        // jamais embarques dans l'APK) et posees sur le manifeste et la licence quand elles
        // couvrent l'instant, a l'heure de Paris et avec la comparaison exacte du web
        // (start_date/end_date + daily_start_time/daily_end_time). Le lanceur dessine le cadenas
        // OUVRT quand la chaine porte une fenetre (regle du web <Lock isOpen={!!promos} />) et
        // annonce la fenetre sur la fiche. Mesure du 07/12 : Paris Premiere (28) gratuite tout
        // decembre, Melody (781) 19:00-20:30 tous les jours, Ligue 1+ (39) le 13/12.
        // 1.5.9-droits (129) : le cadenas suit desormais la regle de Free elle-meme. Le jeton
        // x-fbx-rights-token (le meme que result.token de api/v3/user/rights_proxad) est decode
        // localement : rights.packs et rights.channels, croises avec service_plan.packs et le
        // drapeau free_access (regle ln(...) + isLocked du bundle web). Le compte de test n'a
        // aucun abonnement : 35 Eurosport 1 doit rester sans cadenas (pack offert), 31 RMC Sport 1
        // et 162 OCS avec. Les preuves de licence (accordee/refusee) gardent la main dessus.
        // 1.5.10-carte (130) : l'heure de fin de la fenetre gratuite se lit sur la carte
        // (« -> 23:59 », content-desc « fenetre gratuite jusqu'a 23:59 ») et plus seulement sur la
        // fiche ; et les deux souvenirs d'acces de SyncStore deviennent exclusifs (dernier etat
        // gagne), mesure 07/12 : 809 etait a la fois dans licence.ok et licence.blockee.
        // 1.5.11-marque (131) : les trois visuels embarques (icone du lanceur, banniere, logo
        // de chargement) etaient tires des visuels officiels de tv.free.fr, sur lesquels nous
        // n'avons aucun droit. Ils sont remplaces par une marque dessinee de zero par
        // IA/tools/logo-freetv.py (Pillow, aucune ressource externe) : vieux teleiseur a antenne
        // + triangle de lecture, palette maison (#0FCCCE sur #12161B).
        // 1.5.12-logo (132) : la marque « teleiseur a antenne » ne plait pas a l'utilisateur, il
        // veut le mot « Free TV » seul, dans la police du titre de la grille. Les TTF Roboto ont
        // ete copies de /system/fonts de la BRAVIA (IA/fonts/, Apache 2.0 verifiee dans la table
        // de noms) : `sans-serif-light` + BOLD y est rendu par Roboto-Medium, donc le mot du logo
        // est exactement la fonte de l'interface. L'ecran de chargement devient un TextView (aucun
        // PNG) ; icone et banniere du lanceur sont seules rasterisees.
        // 1.5.13-focus (133) : l'etat « sous le curseur » se voit enfin sur le bandeau d'onglets
        // et sur les cartes de page. jusque la seul l'onglet RETENU changeait d'aspect, donc un
        // deplacement sur le bandeau ou vers « chaines suivantes » se faisait a l'aveugle
        // (signale par l'utilisateur le 07/12). Onglet retenu = pastille pleine d'accent ;
        // curseur = trait blanc 2 dp + gras ; les deux se cumulent. `selected` est pose pour la
        // sonde uiautomator.
        // 1.5.14-favori (134) : l'etoile de l'entete porte enfin son etat. Elle restait identique
        // quel que soit le curseur et quel que soit l'etat du favori : impossible de savoir si
        // Menu allait ajouter ou retirer (signale par l'utilisateur le 07/12). Favori deja ajoute
        // = pastille pleine d'accent, etoile sombre ; sinon contour accent ; curseur = trait blanc
        // 2 dp. L'etat suit la chaine sous le curseur (rappelle dans describe) et le dump
        // uiautomator le lit via content-desc/selected.
        // 1.6.0-grille (135) : la grille devient une RecyclerView, comme l'application Free (son
        // APK rend ses chaines dans `channel_item.xml`). Les 690 numeros ne tenaient plus ni dans
        // le GPU de la BRAVIA 2015 ni dans ses 192 Mo de heap, d'ou les pages de 48 cartes et leurs
        // deux cartes « chaines precedentes / suivantes » — un defilement que personne ne trouvait.
        // Maintenant seules les rangees a l'ecran existent et le balayage est continu : au bord
        // droit d'une rangee la fleche droite passe en debut de rangee suivante (et pareil a gauche),
        // ce que le systeme de focus ne sait pas faire (la carte visee est hors de son cone).
        // Prog +/- sautent desormais les chaines a cadenas ferme, dans la grille comme dans le
        // lecteur (demande du 07/12) : la regle des preuves est partagee dans ChannelAccess.
        // 1.6.1-canal (136) : les chaines que le plan marque `from_canalplus` (44-49, et les memes
        // flux aux 157-160, 242, 380) ne sont pas licenciees par license.oqee.net. Mesure du 07/12
        // 23:52 (IA/logs/tv-44-licence-refusee-2352.log) : 11 tentatives sur 44 a 49, toutes
        // `HTTP 200` avec un corps de 0 octet et `invalid_request` en ~0,5 s, pendant que 35
        // Eurosport 1 et 50 Disney Channel recoivent `PlayAllowed=True`. Elles n'ont PAS de cadenas
        // — leur `free_access` du plan est le defaut true — d'ou l'ecran incoherent (« 44 licence
        // refusee, pourtant pas de cadenas »). tv.free.fr ne passe pas par la licence Free pour
        // elles : il monte un lecteur CANAL+ dans une iframe et teste
        // `auth.tvRights.payload.canal_rights.channels` (`hasCanalPlusRights`). D'ou : drapeau
        // `canalplus` embarque, puce « CANAL+ » sur la carte, droit CANAL+ lu dans le jeton de
        // droits (`AccountRights.canalAbonne`), et Prog +/- qui les saute — de la 35 la fleche
        // menait a la 44 murnee, elle mene desormais a la 50 (10 chaines ecartees, banc
        // `grille-audit.py`). Une cle accordee pendant la session (`ChannelAccess.markAccordee`)
        // rouvre la chaine et fait tomber la puce : une fenetre de promo reste gagnante.
        // Aussi : la fleche du haut depuis la premiere rangee pose le curseur sur l'onglet RETENU
        // (et non sur son voisin de geometrie), et le contour de la carte du curseur n'est plus
        // rogne (translationZ + marge interieure de la grille) — les deux corrections validees a
        // l'ecran le 07/12 mais jamais archivees dans 1.6.0-grille.apk.
        // 1.6.2-preuve (137) : la preuve d'acces est enfin rattachee a la chaine qui l'a recue.
        // Mesure du 08/12 sur la BRAVIA, signalee par l'utilisateur : de la 50, Prog - ramenait sur
        // la 44 (une CANAL+ que le zapping doit sauter), puis 35, puis Prog + de nouveau sur 44.
        // Cause : le bloc qui enregistre la licence lisait `channel` et `NativeDashFlow.lastLicence`
        // (globaux) APRES la fin du cycle. Or `restartFlow` attend que `flowRunning` retombe pour
        // pointer `channel` sur la chaine zappee : la cle de la 50 etait donc ecrite au nom de la 44
        // — en memoire (`ChannelAccess.accordeeSession`, qui rend la 44 zappable) et en base
        // (`licence.ok` contenait 44 et 49, deux CANAL+ jamais licenciees ; 809 figurait a la fois
        // dans les clefs accordees et dans les refus). Chaque cycle porte desormais sa propre preuve
        // (`AtomicReference` chez NativeDashFlow) et sa propre chaine, enregistrees pendant que le
        // cycle est encore seul en cours. Le refus d'une CANAL+ s'affiche en message collant
        // (lecteur CANAL+ separe) au lieu du laconique « licence invalide ».
        // 1.6.3-favoris (138) : les favoris deviennent accessibles avec la telecommande de
        // l'utilisateur. Mesure du 08/12 sur sa RMT-TX100D : elle n'envoie ni Menu (82) ni Etoile,
        // donc aucune des touches de FAVORITE_KEYS n'est atteignable et le seul raccourci etait
        // l'etoile de l'entete --- hors de portee quand la chaine visee n'est pas dans la premiere
        // rangee, puisque le bandeau d'onglets est passe par la fleche du haut. D'ou l'appui long
        // sur OK sur une carte (Android declenche performLongClick sur DPAD_CENTER des qu'un
        // OnLongClickListener est pose, et annule le clic simple : OK court lit, OK maintenu
        // favori), qui remplace le geste precedent (OK maintenu ouvrait la liste des regions,
        // deja disponible sur « ? » qui livre KEYCODE_TV_TELETEXT). Les textes qui promettaient
        // « Menu : ajouter aux favoris » (fiche d'une chaine, etat vide de l'onglet Favoris)
        // disent desormais le geste qui marche, et toggleFavorite accepte la carte visee par
        // l'appui long plutôt que de dependre du souvenir du curseur.
        // 1.6.4-purge (139) : les preuves heritees d'un bug corrige sortent de la preference.
        // `licence.ok` contenait 44 et 49, deux CANAL+ que license.oqee.net n'a jamais licencies
        // (phase 8 du banc du 08/12) : la course corrigee en 1.6.2-preuve avait ecrit leurs clefs
        // au nom de la chaine zappee. Elles etaient inertes (canalNonLisible ne regarde que la
        // preuve de la session) mais faisaient perdre du temps a chaque lecture de journaux, et
        // pouvaient en faire douter du bon fonctionnement du zapping. D'ou
        // `SyncStore.nettoyerPreuvesCanal`, appele avant que la grille lise les preuves, et le
        // garde-fou cote ecriture (`rememberLicence` ne doit plus rien ecrire sur un flux CANAL+).
        // 1.6.5-aide (140) : la barre d'aide du bas de grille promettait « Menu : favori », une
        // touche que la RMT-TX100D n'envoie pas (mesure 08/12, capture de la grille). Elle dit
        // desormais le geste qui marche depuis 1.6.3 : OK maintenu.
        // 1.6.6-relache (141) : l'appui long ne lance plus la chaine au relachement. Mesure du
        // 08/12 par l'utilisateur sur la 12 Gulli : le favori etait bien ajoute, mais la chaine
        // demarrait a la fin du geste. Sur Android 7, `View.onKeyUp` appelle `performClick()` sur
        // DPAD_CENTER sans tenir compte du clic long deja traite (le drapeau qui annule le clic
        // n'est pose que dans le chemin tactile). Le lanceur filtre donc le relachement dans
        // `dispatchKeyEvent`, un cran avant l'arbre de vues, et remet la carte a l'etat repose.
        // 1.6.7-favori-long (142) : l'appui long ne lance plus la chaine, par aucun chemin.
        // Le filtre du seul relachement (1.6.6) n'a pas suffi, mesure du 08/12 par
        // l'utilisateur : le premier geste etait propre, les suivants (retirer puis remettre
        // l'etoile de la 12) ont lance la chaine. Deux sources possibles, toutes deux bouchees :
        // un OK REPETE qui tombait dans le repli de onKeyDown appelait start(), et le clic d'une
        // carte recycleee apres la reconstruction de la grille (`render` fabrique un autre
        // RecyclerView). `launch` refuse donc toute lecture dans les 1500 ms qui suivent un favori
        // bascule, un OK repete n'est plus une demande de lecture, et un appui neuf efface le
        // filtre du relachement. Les evenements OK sont journalises (count, isLongPress, vue
        // focalisee) pour que la prochaine mesure repose sur le journal et non sur une supposition.
        // 1.6.8-etoile (143) : l'etoile de l'entete n'est plus une cible, seulement un temoin.
        // Demande du 08/12 : « on pourrait desactiver la selection de l'etoile en haut a droite,
        // elle ne permet pas reellement de mettre en favoris toutes les chaines — ou la laisser non
        // clicable ». Elle dependait de la carte sous le curseur, ce que rien a l'ecran ne disait,
        // et elle ajoutait un cran au deplacement (une montee de plus depuis les onglets). Elle
        // reste affichee, avec l'etat de la chaine sous le curseur (pastille pleine = favori) et le
        // libelle complet dans la description, mais elle ne se focus ni ne se clique plus : le
        // raccourci est l'appui long sur la carte, ou Menu/Etoile ailleurs.
        // 1.6.9-reprise (144) : la grille ne se pose plus sur une chaine que ce moteur ne sait pas
        // lire. Mesure du 08/12, signalee par l'utilisateur (« pourquoi on arrive directement sur la
        // 44 sur la grille ? ») : `derniere.numero` valait 44, une CANAL+ ou un banc etait passe en
        // zappant (licence refusee 0,5 s plus tard) — curseur, fiche et temoin favori annoncaient
        // donc une chaine qu'aucun decodeur n'ouvre. `memoriserReprise` (lecteur) n'enregistre que
        // ce qui est lisible, meme regle que le zapping Prog +/-, et le lanceur ignore une reprise
        // non lisible en laissant la preference en place (une fenetre de promo lui rendrait son
        // droit). Le poste garde 44 en base : c'est le lanceur qui ne s'y pose plus.
        // Numérotation de ce dépôt public : elle repart de 1. Les versions de développement
        // (1.0 → 1.6.9, versionCode 1 → 144) restent chez l'auteur, avec leurs archives.
        versionCode = 1
        versionName = "1.0.0"
        // Le bandeau du lecteur affiche ce tampon : impossible de confondre un APK installe
        // avec un APK reconstruit et jamais pose (erreur de mesure deja vecue).
        buildConfigField("String", "BUILD_STAMP",
            "\"${LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))}\"")
    }

    signingConfigs {
        // Cle de test locale (keytool, hors depot) : l'appareil cible n'a pas de cle
        // de developpeur, on signe donc soi-meme pour installer en sideload.
        create("localDebug") {
            storeFile = file(rootDir.resolve("keystore/debug.keystore"))
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("localDebug")
        }
        release {
            isMinifyEnabled = false
            // Meme cle que les builds de developpement (keystore/debug.keystore, non versee) :
            // une release s'installe donc par-dessus l'app deja reglee sur la TV, sans perdre
            // les decalages audio ni les favoris. Une cle separee imposerait de desinstaller.
            signingConfig = signingConfigs.getByName("localDebug")
        }
    }

    lint {
        // Lint doit telecharger lint-gradle : ce build est mene hors connexion (--offline).
        // Desactive pour la release locale ; les controles utiles sont faits a la main :
        // signature verifiee, installation sur la TV, essai du direct.
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.11.0")
    // Grille deroulante (1.6.0) : comme l'application officielle, qui rend ses chaines dans une
    // RecyclerView (son APK porte `channel_item.xml`). Seules les rangees visibles existent :
    // 690 cartes x 11 vues ne tiennent pas dans les 192 Mo de heap de la BRAVIA (mesure
    // dalvik.vm.heapgrowthlimit), 48 pages non plus.
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}
