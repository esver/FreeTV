# Free TV — lecteur du direct sur Android TV (Android 7)

Application écrite pour un téléviseur **Sony BRAVIA 2015** (Android 7.0, `armeabi-v7a`) : grille de
chaînes à la télécommande, puis lecture native en DASH + Widevine **L1** matériel. Pas de Shaka, pas
d'ExoPlayer, pas de décodage logiciel. La page officielle ne sert qu'à obtenir la session ;
l'interface, le décodeur, l'audio et la synchro sont entièrement développés ici.

**Ce dépôt repart de zéro** : version `1.0.0`, `versionCode 1`. Les versions 1.0 → 1.6.9 développées
depuis novembre 2026 sont l'histoire privée du projet, publiée en « Releases » ; ici la numérotation
recommence, comme dans un dépôt que l'on ouvre.

La documentation complète (architecture, carte des touches selon la télécommande, rôle de chaque
fichier, réglage de la synchro image/son, extras adb) est dans
[`freetv-webview/README.md`](freetv-webview/README.md).

## Arborescence

    freetv-webview/   le projet Gradle (l'application) — son README est la documentation
    tools/            preparer-depot.sh (la commande d'installation) et quatre scripts : la table
                      des chaînes, les logos, l'icône, le contrôle hors TV
    fonts/            Roboto (Apache 2.0) servant à dessiner l'icône et la bannière

## Avant le premier build

Les logos des chaînes ne sont **pas** dans ce dépôt : ce sont des marques de tiers servies par le CDN
de l'opérateur. Une seule commande les ramène, et contrôle au passage que la table embarquée et les
images tombent d'accord :

```bash
bash tools/preparer-depot.sh
```

Sans eux l'application reste utilisable : la carte masque son image et garde le numéro et le nom de la
chaîne (`ChannelLogos.apply`).

La même commande se relance sans crainte quand le plan de service bouge — une chaîne de plus, un logo
remplacé. `tools/logos-tv.py` tient un cache d'empreintes (`data/logos-empreintes.json`, hors dépôt) et
ne retélécharge que les logos **nouveaux ou changés** : mesuré le 08/12, 690 téléchargements au premier
passage puis **0 au second, en 0,2 seconde**. Options : `TABLE=0` pour ne pas relire le plan,
`LARGEUR=96` pour d'autres tailles de cartes, `FORCE=1` pour tout recharger, `MENAGE=1` pour supprimer
l'image des chaînes sorties du plan.

## Reconstruire l'APK

Prérequis : JDK 17 ou plus (21 utilisé), SDK Android 34, connexion internet au premier lancement.

```bash
cd freetv-webview
mkdir -p keystore && keytool -genkeypair -v -keystore keystore/debug.keystore \
  -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 \
  -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
echo "sdk.dir=/chemin/vers/android-sdk" > local.properties
./gradlew :app:assembleDebug
```

La clé et `local.properties` ne sont pas dans le dépôt : la clé de test est locale (Android 7 ne
fournit pas de clé de développeur exploitable en sideload), et `debug` comme `release` signent avec
elle pour qu'une nouvelle version s'installe par-dessus l'ancienne sans perdre réglages ni favoris.

L'APK est dans `freetv-webview/app/build/outputs/apk/debug/app-debug.apk` ; il s'installe par
`adb connect <ip>:5555` puis `adb install -r -d`.

Avec la même clé de signature, cette version s'installe par-dessus une version antérieure dont le
`versionCode` est plus élevé — mais il faut `adb install -r -d` : sans le `-d`, le téléviseur refuse
(`INSTALL_FAILED_VERSION_DOWNGRADE`, mesuré sur la BRAVIA). Favoris, région et décalages audio sont
conservés, ils vivent dans les préférences de l'application.


## Mettre à jour les chaînes

La liste des chaînes et les logos ne sont pas tenus à la main : `tools/chaine-map.py` relit le plan de
service déjà utilisé par la page officielle et réécrit `data/chaines.tsv` et la table embarquée
`ChannelData.kt` ; `tools/logos-tv.py` récupère les images ; `tools/grille-audit.py` vérifie la
cohérence **sans allumer le téléviseur**. `data/` est générée, elle n'est pas dans le dépôt.

```bash
bash tools/preparer-depot.sh     # les trois d'un coup, et il ne retélécharge que ce qui a changé
```

Le détail des règles de tri — ce qui entre ou non dans la table, pourquoi les chaînes CANAL+ sont
traitées à part — est en tête de `tools/chaine-map.py` et dans `freetv-webview/README.md`.

## Ce que ce dépôt ne contient pas

- `ref/` : la décompilation de l'application officielle, gardée par l'auteur comme documentation
  d'interopérabilité. Ni notre code, ni à redistribuer.
- `releases/` : les APK historiques, publiées en « Releases » de l'hébergeur et non dans le git.
- Les journaux de mesure, captures d'écran et le journal d'ingénierie de l'auteur : ils portent des
  valeurs de compte et l'adresse du téléviseur.

## Licence

Le code de ce dépôt — sources Kotlin, scripts de `tools/`, scripts de build, documentation — est sous
**GNU GPL‑3.0 ou, au choix, version postérieure** (`LICENSE`), Copyright (C) 2026 esver. Les fichiers
portent un en‑tête `SPDX-License-Identifier: GPL-3.0-or-later`. Si tu publies une version modifiée,
la GPL‑3.0 demande de la republier sous la même licence, d'en garder les avis et d'indiquer les
modifications (article 5 b).

`NOTICE` énumère ce que cette licence **ne couvre pas** — logos de chaînes, données du plan de
service, captures — et signale les emprunts sous Apache‑2.0 (AndroidX, Roboto, wrapper Gradle). Les
polices Roboto étant redistribuées ici, `fonts/LICENCE-Roboto.txt` doit accompagner toute
redistribution.

## À lire avant de publier

Le code est développé ici ; **les données ne le sont pas** : noms, identifiants, URL du CDN et près de
700 logos de chaînes viennent du plan de service de l'opérateur, et l'application parle à ses domaines
(`api.oqee.net`, `tv.free.fr`, `api-proxad.oqee.net`). Ce projet n'est ni officialisé, ni soutenu, ni
autorisé par cet opérateur ; il suppose un abonnement régulièrement souscrit et un usage privé. Une
diffusion publique pose une question de marque et de droits sur les logos et les données : à trancher
avant de rendre le dépôt public.
