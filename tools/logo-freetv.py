#!/usr/bin/env python3
# Copyright (C) 2026 esver
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Ce script fait partie de Free TV : logiciel libre redistribuable et modifiable
# selon la licence Publique Generale GNU (version 3 ou, au choix, version posterieure).
# Texte integral dans le fichier LICENSE.
"""Fabrique la marque de l'application : icone du lanceur et banniere 16/9, en mot-texte.

Demande de l'utilisateur (07/12) : le dessin « teleiseur a antenne » ne lui plait pas, il veut
quelque chose de simple — juste « Free TV », dans la meme police que le titre en haut a gauche de
notre grille.

D'ou vient la police : `Typeface.create("sans-serif-light", Typeface.BOLD)` (ChannelLauncherActivity,
ligne du titre) est rendu par Android 7 sur la BRAVIA avec les Roboto de /system/fonts. Les TTF ont
donc ete copies depuis la TV elle-meme (`adb pull /system/fonts/Roboto-Medium.ttf`), dans IA/fonts/ :
c'est la police qui affiche reellement le titre chez lui, pas une approximation. Roboto est sous
Apache License 2.0 (champ 13 de la table de noms du TTF, verifie) : utilisation et redistribution
libres, avec avis de licence (IA/fonts/LICENCE-Roboto.txt).

Aucun visuel de Free n'est utilise : ni le svg `freetv-150x80`, ni le favicon, ni les drawables
`logo_freetv_white`/`logo_freetv_colored` de l'APK officiel. « Free TV » est ici du texte courant,
dans une police libre, sur un fond et une couleur que nous avons choisis.

L'ecran de chargement n'a plus besoin de PNG : `BrandLoading` affiche un TextView, donc le mot est
rendu par la police du systeme, identique au titre de la grille au pixel pres.

    python3 IA/tools/logo-freetv.py            # ecrit les PNG cote de l'APK
    python3 IA/tools/logo-freetv.py --apercu   # echantillons dans /tmp pour regarder avant
    python3 IA/tools/logo-freetv.py --barre    # avec le petit trait d'accent du bandeau
"""
import argparse
import os

from PIL import Image, ImageDraw, ImageFont

ACCENT = (15, 204, 206, 255)      # #0FCCCE, l'accent du bandeau et du lecteur
BLANC = (255, 255, 255, 255)      # #FFFFFF, COLOR_TEXT du titre
FOND = (18, 22, 27, 255)          # #12161B, le fond de la grille
TEXTE = "Free TV"
SUPER = 4                         # rendu en 4x puis reduction LANCZOS : net a petites tailles

RACINE = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..')
RES_DIR = os.path.join(RACINE, 'freetv-webview', 'app', 'src', 'main', 'res', 'drawable-nodpi')
POLICE = os.path.join(RACINE, 'fonts', 'Roboto-Medium.ttf')


def fond_plein(largeur, hauteur, rayon=None):   # rayon ignore : meme signature qu'arrondi
    """Fond de lanceur sans aucune decoupe : un seul aplat, du bord au bord.

    Mesure 07/12 dans le lanceur de la BRAVIA : le lanceur dessine sa propre tuile arrondie
    (rayon ~12 px) par-dessus la notre (rayon 28 px dans `banner.png`). Les deux rayons etant
    differents, des coins plus clairs apparaissaient aux quatre coins de la tuile — le reproche
    de l'utilisateur. Avec un aplat jusqu'au bord, le lanceur fait ce qu'il veut : la couleur des
    coins reste celle du logo, donc le rendu est uniforme.
    """
    return Image.new('RGBA', (largeur, hauteur), FOND)


def arrondi(largeur, hauteur, rayon):
    """Ancienne decoupe en rectangle arondi, gardee sur option (--arrondi) pour comparer."""
    masque = Image.new('L', (largeur * SUPER, hauteur * SUPER), 0)
    ImageDraw.Draw(masque).rounded_rectangle([(0, 0), (largeur * SUPER - 1, hauteur * SUPER - 1)],
                                             radius=rayon * SUPER, fill=255)
    masque = masque.resize((largeur, hauteur), Image.LANCZOS)
    fond = Image.new('RGBA', (largeur, hauteur), FOND)
    fond.putalpha(masque)
    return fond


def mot(largeur, hauteur, marge=0.14, fond=None, barre=False, couleur=BLANC):
    """Le mot `TEXTE` centre dans un cadre largeur x hauteur, corps ajuste pour remplir la place."""
    cible = Image.new('RGBA', (largeur, hauteur), (0, 0, 0, 0))
    if fond is not None:
        cible.paste(fond, (0, 0))

    utile_l = largeur - 2 * int(largeur * marge)
    utile_h = hauteur - 2 * int(hauteur * marge)
    dess = ImageDraw.Draw(cible)
    corps = 8
    while True:                                   # on monte le corps tant que ca tient
        police = ImageFont.truetype(POLICE, corps * SUPER)
        boite = dess.textbbox((0, 0), TEXTE, font=police)
        if (boite[2] - boite[0]) > utile_l * SUPER or (boite[3] - boite[1]) > utile_h * SUPER:
            break
        corps += 1
    police = ImageFont.truetype(POLICE, corps * SUPER)
    boite = dess.textbbox((0, 0), TEXTE, font=police)
    largeur_mot, hauteur_mot = boite[2] - boite[0], boite[3] - boite[1]

    if barre:                                     # le trait d'accent du bandeau, a droite du mot
        largeur_barre = int(utile_l * 0.012)
        hauteur_barre = int(hauteur_mot * 0.92)
        total = largeur_mot + largeur_barre * SUPER * 2
    else:
        largeur_barre, hauteur_barre, total = 0, 0, largeur_mot

    grand = Image.new('RGBA', (total + 2 * LARGE_MARGE, hauteur_mot + 2 * LARGE_MARGE), (0, 0, 0, 0))
    gd = ImageDraw.Draw(grand)
    gd.text((LARGE_MARGE - boite[0], LARGE_MARGE - boite[1]), TEXTE, font=police, fill=couleur)
    if barre:
        gd.rectangle([largeur_mot + LARGE_MARGE + LARGE_MARGE // 2, LARGE_MARGE,
                      largeur_mot + LARGE_MARGE + LARGE_MARGE // 2 + largeur_barre,
                      LARGE_MARGE + hauteur_barre], fill=ACCENT)
    grand = grand.resize((grand.width // SUPER, grand.height // SUPER), Image.LANCZOS)
    cible.alpha_composite(grand, ((largeur - grand.width) // 2, (hauteur - grand.height) // 2))
    return cible


LARGE_MARGE = 40 * SUPER


def main():
    examen = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    examen.add_argument('--apercu', action='store_true',
                        help='ecrire dans /tmp au lieu de l\'arbre de l\'application')
    examen.add_argument('--barre', action='store_true',
                        help='ajouter le trait d\'accent (#0FCCCE) a droite du mot')
    examen.add_argument('--arrondi', action='store_true',
                        help='decouper le fond en rectangle arondi (par defaut : aplat plein, '
                             'sans decoupe, pour que les coins de la tuile restent uniformes)')
    options = examen.parse_args()

    dossier = '/tmp' if options.apercu else RES_DIR
    os.makedirs(dossier, exist_ok=True)

    rendre = lambda *a, **k: mot(*a, barre=options.barre, **k)
    habille = arrondi if options.arrondi else fond_plein
    # 1) Icone du lanceur : 320 x 320 (le lanceur l'echelle a ~140 px et peut la masquer en rond).
    rendre(320, 320, marge=0.10, fond=habille(320, 320, 56)).save(os.path.join(dossier, 'ic_launcher.png'))
    # 2) Banniere 16/9 : c'est elle que le lanceur Sony affiche comme tuile (mesure : 256 x 144 px
    #    a l'ecran, soit 16/9). Le nom de l'application est ecrit par le lanceur, la banniere ne
    #    porte que le mot.
    rendre(640, 360, marge=0.14, fond=habille(640, 360, 28)).save(os.path.join(dossier, 'banner.png'))
    # 3) Grande version, seulement pour l'apercu : l'ecran de chargement est un TextView, il
    # n'embarque donc aucun PNG (900 x 200 pour previsualiser ce que rendra 46sp sur 1920 px).
    if options.apercu:
        rendre(900, 200, marge=0.06).save(os.path.join(dossier, 'marque.png'))

    for nom in (('ic_launcher.png', 'banner.png', 'marque.png') if options.apercu
                else ('ic_launcher.png', 'banner.png')):
        chemin = os.path.join(dossier, nom)
        print('%-18s %s  %d o' % (nom, Image.open(chemin).size, os.path.getsize(chemin)))


if __name__ == '__main__':
    main()
