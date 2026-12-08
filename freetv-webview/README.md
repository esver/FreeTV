# Free TV — application Android TV (ce dossier)

Lecteur du direct de la TV Free sur un téléviseur **Sony BRAVIA 2015** (Android 7.0, SDK 24,
`armeabi-v7a`, 1920×1080, tas mémoire 192 Mo). L'interface et la lecture sont **maison** : aucune
Shaka, aucun ExoPlayer, aucun Widevine logiciel — la page web officielle ne sert plus qu'à obtenir la
session, puis un lecteur natif DASH + `MediaDrm` (Widevine **L1**, décodage matériel sécurisé) prend
la main.

| | |
|---|---|
| Version | `1.0.0` (versionCode 1) : ce dépôt repart de zéro, les versions d'avant sont chez l'auteur |
| `applicationId` | `local.freetvwebview` (volontairement sans lien avec un domaine personnel) |
| SDK | `compileSdk` 34, `targetSdk` 34, `minSdk` 24 (Android 7.0) |
| Filtre d'ABI | aucun : l'APK est universel, il tourne où `armeabi-v7a` existe |
| Poids de l'APK debug | ≈ 8,8 Mo (690 logos de chaînes embarqués dans `res/drawable-nodpi`) |
| Définition demandée | 720 p maximum (`MAX_HEIGHT`, `app/src/main/java/local/freetvwebview/NativeDashFlow.kt:50`) |
| Durée de lecture | illimitée (`maxrun` vaut 0 par défaut ; l'option adb reste ouverte pour les bancs) |

## Ce qu'elle fait

- Grille de toutes les chaînes du plan Free, avec cadenas « abonnement requis », puce « CANAL+ » pour
  les flux que ce lecteur n'a pas le droit d'ouvrir, favoris, sélecteur d'onglets
  (Toutes les chaînes / Favoris / catégories), guide des programmes et logos.
- Zapping clavier : numéros (saisie comme sur une télécommande), Prog + / Prog − qui sautent les
  chaînes fermées, OK, OK maintenu pour un favori.
- Lecture native : manifeste DASH lu et parsé par l'appli, segments ISO BMFF déchiffrés par la voie
  Widevine L1 du système, vidéo H.264 sur `SurfaceView`, **audio posée elle-même** sur `AudioTrack`
  avec asservissement en boucle fermée de la latence image ↔ son.
- Sous-titres, choix de piste audio, réglage fin du décalage à la télécommande.
- Le direct uniquement : ni replay, ni fois décalée, ni enregistrement.

## Le démarrage, en trois temps

1. **`MainActivity`** (`app/src/main/java/local/freetvwebview/MainActivity.kt:33`) ouvre la page
   officielle dans une WebView **rendue invisible** : c'est elle qui gère la connexion (cookies
   conservés) et installe les en-têtes de licence (`authorization`, `x-fbx-rights-token`…). Ces
   en-têtes sont recopiés tels quels dans `SessionBridge`, et l'écran d'attente brandé
   (`BrandLoading`) affiche le numéro de version en bas à gauche. Si l'appareil n'a pas la racine
   Let's Encrypt, `TrustAnchors` propose le certificat embarqué (`app/src/main/assets/certs/`) et
   l'avertissement est affiché à l'écran, jamais sauté en silence.
2. **`ChannelLauncherActivity`** (grille) prend la main dès la session chaude ; les cadenas sont
   décidés dès la première carte parce que les droits du compte sont relus depuis les en-têtes
   (`AccountRights.depuisEntetes`) puis revalidés en réseau.
3. **`NativePlayerActivity`** (lecteur) est lancé par OK, un numéro ou Prog + / Prog −.

Rien de ce qui touche l'authentification n'est journalisé : les jetons ne passent jamais dans logcat.

## Télécommande

Touche **mesurée** sur la RMT-TX100D de la BRAVIA : elle n'envoie **ni Menu (82) ni Étoile**, et sa
touche « ? » livre `KEYCODE_TV_TELETEXT` (233). `KEYCODE_ESCAPE` (111) arrive en plus de Retour.

Dans la grille (`ChannelLauncherActivity`) :

| Touche | Effet |
|---|---|
| Flèches | déplacement dans la grille ; à droite du dernier élément, on repart au début de la ligne suivante |
| Haut depuis la 1ʳᵉ rangée | pose le curseur sur l'onglet retenu (c'est le plafond : l'étoile du haut ne se sélectionne plus) |
| OK | lance le direct de la carte |
| **OK maintenu** | ajoute / retire la carte des favoris (seul raccourci possible sur cette télécommande) |
| 0‑9 | numéro de chaîne ; un numéro unique démarre la lecture |
| Prog + / Prog − | déplace le curseur d'une chaîne (dans le lecteur, ces touches zappent vraiment) |
| Info / « ? » | sélecteur de région pour un numéro régional (ex. 3 → France 3 Bretagne, région mémorisée) |
| Retour / Escape | referme le sélecteur de région, sinon quitte l'application |

Dans le lecteur (`NativePlayerActivity`) :

| Touche | Effet |
|---|---|
| Bleu | réglage du décalage (le bandeau des mesures) |
| Verte | piste audio suivante |
| Jaune | fiche du programme |
| Rouge | sous-titres |
| Info / « ? » | affiche ou masque le bandeau de mesure (appliqué immédiatement) |
| Page + / Page − (aussi `+`, `-`, FF, REW) | décalage audio manuel de ± 40 ms, cumulable, recentré par un re-zapping |
| Étoile | favori pour la chaîne regardée (les télécommandes qui l'ont) |
| Prog + / Prog − | chaîne suivante / précédente **que ce moteur sait ouvrir** |
| Dernier canal | rejoue la chaîne lue juste avant, sans repasser par la grille |
| 0‑9 | zapping direct |

## Les fichiers qui comptent

| Fichier | Rôle |
|---|---|
| `MainActivity.kt` | coquille de session (WebView invisible), écran d'attente, avertissement TLS |
| `SessionBridge.kt` | les en-têtes de licence capturés, partagés avec la voie native |
| `ChannelLauncherActivity.kt` | la grille : onglets, favoris, cadenas, clavier, régions |
| `NativePlayerActivity.kt` | écran du lecteur, touches, bandeau de mesure, zapping, reprise |
| `NativeDashFlow.kt` | téléchargement du manifeste et des segments, calendrier de lecture |
| `Mpd.kt`, `Fmp4.kt` | lecture du MPD (pistes, DRM) et des boîtes ISO BMFF / échantillons chiffrés |
| `NativeLicense.kt`, `NativeDrmProbe.kt` | échange de licence Widevine avec `api.oqee.net` |
| `NativeAudio.kt`, `MediaClock.kt` | pose de l'audio sur `AudioTrack` et asservissement de la synchro |
| `Subtitles.kt` | segments TTML/WEBVTT du direct |
| `ChannelData.kt` | table embarquée des chaînes — **générée**, voir plus bas |
| `ChannelMap.kt`, `ServicePlan.kt` | correspondances numéro ↔ identifiants, plan de service |
| `AccountRights.kt`, `ChannelAccess.kt` | droits réels du compte, cadenas, chaînes CANAL+ |
| `ParentalCodeActivity.kt`, `ParentalAccess.kt` | saisie du code parental, jeton `X-Fbx-Cat-5-Token` |
| `SyncStore.kt` | favoris, dernière chaîne lue, décalages et région (SharedPreferences) |
| `Epg.kt` | guide des programmes |
| `TrustAnchors.kt` | racine Let's Encrypt rattrapée sur Android 7 |
| `NativeLocalTest.kt`, `SecureDecodeProbe.kt`, `NativeLicenseProbe.kt`, `AccountProbe.kt` | sondes et bancs, lancées par adb |

## Le réglage qui a coûté cher : l'asservissement image ↔ son

`MediaClock` compare l'horloge vidéo (PTS posés sur la Surface) au contenu **réellement posé** sur la
sortie audio par `NativeAudio`, et corrige petit à petit. Règle non négociable, posée par
l'utilisateur : **on ne coupe jamais le son pour recoller l'image** — c'est l'image qui glisse.
Les lois de correction sont commentées dans `MediaClock.kt` et `NativeAudio.kt`, avec les
mesures qui les ont fait naître. Les bancs qui ont servi à les régler (suites à la TV,
jugement à l'oreille, erreur labiale, relevés CPU) restent chez l'auteur.

## Compiler

Prérequis : JDK 21, SDK Android 34, Gradle 8.7 (le wrapper `gradlew` est suivi par git).

```bash
cd freetv-webview
./gradlew :app:assembleDebug
```

Deux choses à savoir, parce qu'elles ne sont pas dans le dépôt :

- **la clé de signature** : `keystore/debug.keystore` est volontairement hors dépôt
  (`freetv-webview/.gitignore:6`), sinon le build échoue. Pour la recréer :

  ```bash
  mkdir -p keystore && keytool -genkeypair -v -keystore keystore/debug.keystore \
    -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
  ```

  `debug` et `release` signent avec cette même clé : une nouvelle version s'installe donc
  par-dessus l'ancienne sans perdre les décalages audio, les favoris ni la région.

- **`local.properties`** (`sdk.dir=…`) est aussi hors dépôt : Gradle le régénère ou le lit depuis
  l'environnement.

`build.sh` appelle le wrapper avec un cache Gradle local au projet (écrasable par
`GRADLE_USER_HOME` dans l'environnement) ; `telecharger-deps.sh` remplit ce cache une fois,
après quoi `bash build.sh --offline :app:assembleDebug` se passe de réseau.

L'APK est dans `app/build/outputs/apk/debug/app-debug.apk`. Son nom de version est aussi un tampon
d'horodatage (`BUILD_STAMP`) affiché par le lecteur : impossible de confondre un APK installé avec un
APK reconstruit et jamais posé.

## Régénérer la table des chaînes, les logos et l'icône

Rien n'est tenu à la main : la liste des chaînes, les logos et la marque de l'appli sont **générés**
depuis le plan de service que la page officielle utilise déjà,
`https://api.oqee.net/api/v7/service_plan`, qui répond en clair sans jeton (mesure du 07/12). Les
scripts se lancent **depuis la racine du dépôt** et localisent eux-mêmes où ils écrivent
(`ROOT = Path(__file__).resolve().parents[1]`) ; ils marchent donc aussi dans un dépôt réduit à
l'application + ces quatre scripts.

| Commande (depuis la racine du dépôt) | Lit | Écrit |
|---|---|---|
| `python3 tools/chaine-map.py` | le plan téléchargé — ou `python3 tools/chaine-map.py plan.json` pour relire un plan enregistré | `data/chaines.tsv` (toutes les entrées numérotées ayant un flux DASH) **et** `freetv-webview/app/src/main/java/local/freetvwebview/ChannelData.kt`, la table embarquée avec les régions `FR-A`…`FR-X` |
| `python3 tools/logos-tv.py` | `data/chaines.tsv` | `freetv-webview/app/src/main/res/drawable-nodpi/chain_<numero>.png` (ou `.jpg` selon le CDN) en 128 px, la taille d'une carte en 720 p, **sans retélécharger ce qui est déjà en place** — voir le manifest d'empreintes ci‑dessous ; options `LARGEUR=96`, `FORCE=1`, `MENAGE=1`, `VERBOSE=1` |
| `python3 tools/grille-audit.py` | la table et les logos, **sans lancer l'application** | rien : il dit si la table régénérée est cohérente — numéros uniques, un logo par numéro et aucun logo orphelin, résolution d'un numéro tapé, onglets du bandeau, zapping Prog + / Prog − qui saute ce que ce moteur ne peut pas ouvrir |
| `python3 tools/logo-freetv.py` | les Roboto de `fonts/` (Python + pillow) | `res/drawable-nodpi/ic_launcher.png` et `banner.png` ; `--apercu` écrit des échantillons dans `/tmp` pour regarder avant, `--barre` ajoute le trait d'accent |

Une seule commande rejoue la chaîne complète, et c'est aussi ce qu'on pose sur un dépôt fraîchement
cloné (dans un dépôt public, elle ramène les logos qui n'y sont pas) :

```bash
bash tools/preparer-depot.sh       # plan -> table -> logos -> contrôle
./gradlew :app:assembleDebug       # puis l'APK
```

`TABLE=0` saute la relecture du plan, `LARGEUR=96` change la taille des cartes, `FORCE=1` force le
rechargement de tous les logos, `MENAGE=1` supprime l'image des chaînes sorties du plan, `PARALLELE=8`
dose les téléchargements en parallèle (mesure : 34 logos en 26,8 s, contre ~3 s par logo un par un —
~9 minutes pour les 690 au lieu de ~35).

### Les logos se reprennent là où ils sont

`tools/logos-tv.py` tient un cache, `../data/logos-empreintes.json` (hors dépôt, il se reconstruit) :
une entrée par numéro avec l'URL demandée, la largeur demandée et la largeur réellement reçue, la
taille et l'empreinte SHA‑256 du fichier. Le script ne retélécharge que sur raison objective :

| Motif | Ce qui l'a déclenché |
|---|---|
| `nouveau` | aucune image en place pour ce numéro — une chaîne qui vient d'entrer dans la table |
| `largeur` | la largeur réclamée a changé (`LARGEUR=`), ou celle du fichier en place ne convient pas |
| `plan a change` | le plan pointe vers une autre URL d'icône : Free a remplacé le logo |
| `fichier modifie` | l'empreinte du fichier en place n'est plus celle du téléchargement d'origine |
| `force` | `FORCE=1` |

Mesure du 08/12, sur l'arbre de développement : **premier passage 0 téléchargement** (les 689 images
déjà en place sont seulement enregistrées dans le cache), puis `690 à jour` en **0,2 seconde** à chaque
relance. En isolant trois cas — une image altérée à la main, une URL d'icône changée dans le cache, une
image supprimée — le script ne recharge exactement que ces trois‑là.

Deux pièges vus par la mesure. Le CDN arrive à répondre plus petit que demandé : *Al Aoula International*
sort en 99 px pour une requête `w128` ; c'est la largeur **demandée** qui est comparée, sinon ces images
partiraient en boucle. Et `MAX_NUMERO=` ne voit qu'une partie des chaînes : les orphelins ne sont donc
signalés (et supprimés par `MENAGE=1`) qu'avec la table complète.

`MAX_NUMERO=90` avant `chaine-map.py` ramène la table aux seuls numéros de la TNT, utile pour un essai
rapide. La table embarquée (donc l'APK) est dans le dépôt : la régénération est nécessaire pour
**mettre à jour** les chaînes, pas pour construire.

Les règles de tri de la table sont décidées par la mesure et documentées en tête de
`tools/chaine-map.py` — à reprendre si on touche au script : les entrées `vod`, `fast`, `mosaic`,
`test_channel` et `test_fast` restent hors table (aucun flux jouable, mesure du 07/12 sur des
manifestes vides) ; le numéro 3 est un groupe régional que l'application remplace par la région
choisie sans toucher aux numéros ; un canal qui porte deux numéros du plan garde le plus petit ; les
dix entrées `from_canalplus` sont marquées à part parce qu'elles ne passent pas par la licence DASH
de Free ; et `free_access` absent du plan veut dire « libre », ce qui reste une indication corrigée
par la réponse de licence.

Les polices de `fonts/` sont copiées de `/system/fonts` de la BRAVIA — c'est exactement la police qui
rend le titre de la grille — et sont sous Apache 2.0, avis de licence dans `fonts/LICENCE-Roboto.txt`.
Aucun visuel de Free n'est utilisé pour la marque : « Free TV » est du texte courant dans une police
libre, sur un fond et une couleur choisis ici.

## Installer et piloter depuis adb

```bash
adb connect <ip-de-la-tv>:5555          # débogage USB/réseau activé sur la BRAVIA
adb -s <ip>:5555 install -r -d app-debug.apk
adb -s <ip>:5555 logcat -s FreeTvWebView:V
```

L'icône de l'application démarre la grille. Les extras ci-dessous servent aux bancs, pas à l'usage
courant — ils se passent à `MainActivity` :

| Extra | Effet |
|---|---|
| `--es channel <id>` | chaîne à ouvrir (identifiant du plan, pas le numéro) |
| `--ez native true` | voie native directe, sans passer par la grille |
| `--ez launcher false` | garder la page web à l'écran au lieu de la grille |
| `--es region FR-E` | région imposée pour un numéro régional (codes `FR-A`…`FR-X`) |
| `--es parentalcode <code>` | échange du code parental au démarrage (la valeur n'est jamais journalisée) |
| `--ei maxheight 1080` | plafond de définition demandé |
| `--ei maxrun <ms>` | durée de lecture bornée, pour un banc |
| `--ei audiooffset <ms>` | décalage audio imposé, pour mesurer l'asservissement |
| `--ez probe true` / `--ez probeaccount true` | sondes de licence et de droits du compte |
| `--ez accept_tls true` | consentir au contournement TLS pour un banc (affiche quand même l'avertissement) |

## Ce qui entoure le projet

Le projet se compile seul (`settings.gradle.kts` ne fait qu'`include(":app")`). Trois choses
l'entourent à la racine du dépôt :

| Chemin | Sert à quoi |
|---|---|
| `../tools/` | quatre scripts : `chaine-map.py` (la table des chaînes), `logos-tv.py` (les logos de cartes), `logo-freetv.py` (l'icône et la bannière), `grille-audit.py` (contrôle de cohérence **sans allumer le téléviseur**) |
| `../fonts/` | polices Roboto servant à **dessiner** l'icône et la bannière ; l'APK n'embarque aucun TTF, il n'utilise que `sans-serif-light` |
| `../data/` | **générée** par `chaine-map.py` : `chaines.tsv` n'est pas dans le dépôt, il se refait à la demande (voir « Régénérer la table des chaînes, les logos et l'icône ») |

Restent chez l'auteur, hors de ce dépôt : une quarantaine de scripts de mesure et de banc à la TV
(`regarder.sh`, `canal-banc.sh`, `synchro-banc.sh`, `dump-focus.py`, `pompe.py`, `labial.py`…), le
journal d'ingénierie où chaque loi d'asservissement est justifiée par une mesure, les journaux et
captures d'écran, les APK des versions précédentes (leur place est dans les « Releases » de
l'hébergeur, pas dans l'historique du git), et la décompilation de l'application officielle, gardée
comme documentation d'interopérabilité et à ne pas redistribuer.

## Licence

Le code de ce projet est sous **GNU GPL‑3.0 ou, au choix, version postérieure** : `LICENSE` à la
racine du dépôt, avis dans `NOTICE`, et en‑tête court `SPDX-License-Identifier: GPL-3.0-or-later` sur
les sources de l'application comme sur les scripts publiés.

Ce que cette licence **ne couvre pas**, faute d'être à accorder par l'auteur : les 690 logos de
chaînes de `app/src/main/res/drawable-nodpi/chain_*`, les données du plan de service (noms, numéros,
identifiants de flux, URL — dans `ChannelData.kt` comme dans `data/chaines.tsv`), les journaux et
captures, et la décompilation de l'application officielle. Les deux premiers se regagnent
avec `tools/logos-tv.py` et `tools/chaine-map.py`, ce qui laisse la place à un dépôt qui
ne les contient pas.

Emprunts signalés : `androidx.webkit` et `androidx.recyclerview` (Apache‑2.0, compatibles GPL‑3.0,
téléchargés au build), le wrapper Gradle (Apache‑2.0), les polices `fonts/Roboto-*.ttf` (Apache‑2.0,
mais redistribuées ici — leur avis `fonts/LICENCE-Roboto.txt` doit accompagner toute redistribution)
et le certificat racine public Let's Encrypt de `app/src/main/assets/certs/`.

## Avant de publier ce dossier ailleurs

- Le code est maison, **les données non** : noms, identifiants, URL du CDN et 690 logos de chaînes
  viennent du plan de service de l'opérateur, et l'application parle à `api.oqee.net` / `tv.free.fr`.
- `keystore/` et `local.properties` sont hors dépôt : sans la clé de test le build échoue — la
  commande pour la recréer est plus haut, dans « Compiler ».
- Le libellé affiché vient de `app/src/main/res/values/strings.xml` (`app_name`), et le nom de projet
  Gradle est encore `FreeTvWebView` (`settings.gradle.kts`) : à aligner si le projet change de nom.
