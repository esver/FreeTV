#!/bin/bash

# Ce fichier fait partie de Free TV, lecteur du direct pour teleiseurs Android anciens.
# Copyright (C) 2026 esver
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Ce programme est un logiciel libre : vous pouvez le redistribuer et/ou le modifier
# selon les termes de la licence Publique Generale GNU (version 3 ou, au choix, version
# posterieure). Le texte integral est dans le fichier LICENSE.
#
# Une seule commande a poser sur un depot fraichement clone : elle ramene ce qui n'est pas
# dans le git parce qu'il n'appartient pas a l'auteur (les logos des chaines) et verifie que
# la table embarquee et les images tombent d'accord.
#
# Elle peut etre relancee sans crainte quand le plan de service bouge (une chaine de plus, un
# logo remplace) : tools/logos-tv.py tient un manifest d'empreintes (data/logos-empreintes.json)
# et ne retélécharge que les logos nouveaux ou changes. Mesure 08/12 : premier passage 690
# telechargements, second 0 telechargement en 0,2 seconde.
#
# Usage :
#   bash tools/preparer-depot.sh              # plan + logos (nouveaux et changes seulement) + controle
#   TABLE=0 bash tools/preparer-depot.sh      # sans relire le plan de service
#   LARGEUR=96 bash tools/preparer-depot.sh   # autres largeurs de logos
#   FORCE=1 bash tools/preparer-depot.sh      # retelecharger tout ce qui est en place
#   MENAGE=1 bash tools/preparer-depot.sh     # supprimer les logos des chaines sorties du plan
#
# Ce qui est ecrit : res/drawable-nodpi/chain_<numero>.png (ou .jpg), data/logos-empreintes.json
# (le cache), et data/chaines.tsv + app/src/main/java/local/freetvwebview/ChannelData.kt si le
# plan est relu. Sorties de build, logos et cache sont ignores par le .gitignore : le depot ne
# contient que le code de l'auteur.
set -euo pipefail

RACINE="$(cd "$(dirname "$0")/.." && pwd)"
cd "$RACINE"

if [ "${TABLE:-1}" = "1" ]; then
    echo "== plan de service -> data/chaines.tsv + ChannelData.kt (TABLE=0 pour sauter cette etape) =="
    python3 tools/chaine-map.py
else
    echo "== plan de service : pas relis (TABLE=0) =="
fi

echo "== logos des chaines (marque de tiers, hors depot) =="
python3 tools/logos-tv.py

echo "== controle de coherence, sans allumer le teleiseur =="
python3 tools/grille-audit.py | tail -6

echo
echo "== etat =="
echo "  logos presents : $(ls freetv-webview/app/src/main/res/drawable-nodpi 2>/dev/null | grep -c '^chain_')"
echo "  reexecutez la meme commande : elle ne retélécharge que ce qui a change"
echo "  construire : cd freetv-webview && bash build.sh :app:assembleDebug"
