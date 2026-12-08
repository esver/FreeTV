#!/usr/bin/env python3
# Copyright (C) 2026 esver
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Ce script fait partie de Free TV : logiciel libre redistribuable et modifiable
# selon la licence Publique Generale GNU (version 3 ou, au choix, version posterieure).
# Texte integral dans le fichier LICENSE.
"""Audit hors TV de la table embarquee : ce que le lanceur et le clavier peuvent vraiment atteindre.

Usage : python3 IA/tools/grille-audit.py
        python3 IA/tools/grille-audit.py --numeros 3 52 136 1993

Verifie, sans lancer l'application :

  1. la table (ChannelData.kt) : numeros uniques, noms non vides, identifiants de manifeste
     numeriques, regions rattachees a un groupe embarque ;
  2. les ressources : un logo (chain_<numero>.png ou .jpg) par numero embarque, et aucun logo
     orphelin (une image sans chaine dans la table) ;
  3. la resolution, comme ChannelMap : un nom, un numero, un identifiant de manifeste, et la
    numeration composee de la telecommande (`typedMatches` + appui exact verrouille). L'index
     « premier gagne » est reproduit (CHANNELS triee par numero croissant) : un flux annonce a
     deux numeros du plan doit se resoudre vers le plus petit ;
  4. les onglets du lanceur, reproduits depuis `ChannelData.CATEGORIES` (dressees par
     chaine-map.py depuis `channels_categories`) : « Toutes les chaines » (toute la table),
     « Favoris », puis les categories que le plan place dans son bandeau
     (`order_in_channel_tab >= 0`) triees par ce rang. Le nombre de pages est annonce par onglet ;
  5. le zapping Prog +/- : `ChannelMap.zapOf` rejoue avec la regle de `ChannelAccess.nonLisible`
     (cadenas ferme OU flux `from_canalplus`). Le banc du 07/12 attendait la 50 depuis la 35 — la
     44 n'a aucun cadenas (son `free_access` du plan est le defaut true) mais `license.oqee.net` la
     refuse (`invalid_request`), donc Prog + doit la sauter.

NOTE du 5 : sans le jeton de droits du compte, `AccountRights.isLocked` est approxime par le seul
drapeau `payant` du plan. A l'ecran, les preuves de licence et les packs du compte en leves une
partie (mesure : 35 Eurosport 1 est `free_access: false` mais se lit) : le zapping annonce ici est
donc le plus restrictif, pas exactement celui de la TV.

Aucun acces TV, aucun reseau.
"""
import re
import sys
import unicodedata
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
KT = ROOT / "freetv-webview" / "app" / "src" / "main" / "java" / "local" / "freetvwebview" / "ChannelData.kt"
LAUNCHER = ROOT / "freetv-webview" / "app" / "src" / "main" / "java" / "local" / "freetvwebview" / "ChannelLauncherActivity.kt"
RES = ROOT / "freetv-webview" / "app" / "src" / "main" / "res" / "drawable-nodpi"
DIGIT_WINDOW = "DIGIT_WINDOW_MS = 1_500L"
FIRST_CATEGORY = "generalist"
PAGE_CARDS = 48


def normalize(value):
    """Copie de ChannelMap.normalize : accents et ponctuations ignores."""
    flat = unicodedata.normalize("NFD", value)
    flat = "".join(c for c in flat if not unicodedata.combining(c))
    return re.sub(r"[^a-z0-9]", "", flat.lower())


DRAPEAUX = ("payant", "adulte", "canalplus")


def read_drapeaux(queued):
    """Drapeaux de fin de constructeur, ecrits par chaine-map.py sous forme nommee.

    `payant = true, adulte = true, canalplus = true` : la forme nommee ne depend plus de l'ordre,
    donc un drapeau ajoute au constructeur ne decalle plus silencieusement les autres (piege
    mesure le 07/12 quand `canalplus` est arrive). La forme positionnelle reste lue pour les
    versions precedentes de la table ; un drapeau absent vaut son defaut Kotlin (false).
    """
    nommes = dict(re.findall(r'(payant|adulte|canalplus)\s*=\s*(true|false)', queued))
    reste = re.sub(r'(payant|adulte|canalplus)\s*=\s*(true|false)', '', queued)
    positions = [v == "true" for v in re.findall(r'\b(?:true|false)\b', reste)]
    out = {}
    for rang, cle in enumerate(DRAPEAUX):
        if cle in nommes:
            out[cle] = nommes[cle] == "true"
        else:
            out[cle] = positions[rang] if rang < len(positions) else False
    return out


def parse_table(text):
    canaux = []
    for m in re.finditer(r'^\s{8}Channel\((\d+), "([^"]*)", "([^"]*)", "([^"]*)", "([^"]*)", '
                         r'"#[0-9A-Fa-f]{6}"([^)]*)\),', text, re.M):
        canaux.append({"number": int(m.group(1)), "name": m.group(2), "direct": m.group(3),
                       "oqee": m.group(4), "category": m.group(5),
                       **read_drapeaux(m.group(6))})
    categories = []
    for m in re.finditer(r'^\s{8}Category\("([^"]*)", "([^"]*)", (-?\d+)\)', text, re.M):
        categories.append({"id": m.group(1), "label": m.group(2), "tab": int(m.group(3))})
    regions = []
    for m in re.finditer(r'^\s{8}Region\((\d+), "([^"]*)", "([^"]*)", "([^"]*)", "([^"]*)"',
                         text, re.M):
        regions.append({"number": int(m.group(1)), "code": m.group(2), "name": m.group(3),
                        "direct": m.group(4), "oqee": m.group(5)})
    return canaux, regions, categories


def main():
    wanted = []
    args = sys.argv[1:]
    if "--numeros" in args:
        at = args.index("--numeros") + 1
        wanted = [int(a) for a in args[at:] if a.isdigit()]
    source = KT.read_text(encoding="utf-8")
    canaux, regions, categories = parse_table(source)
    erreurs = []
    avertissements = []

    # 1. la table
    numeros = [c["number"] for c in canaux]
    if len(set(numeros)) != len(numeros):
        doublons = sorted({n for n in numeros if numeros.count(n) > 1})
        erreurs.append(f"numeros en double dans CHANNELS : {doublons[:10]}")
    if canaux != sorted(canaux, key=lambda c: c["number"]):
        erreurs.append("CHANNELS n'est pas triee par numero croissant : l'index « premier gagne » "
                       "de ChannelMap ne designerait plus le plus petit numero")
    for c in canaux:
        if not c["name"].strip():
            erreurs.append(f"numero {c['number']} : nom vide")
        if not c["direct"].isdigit():
            erreurs.append(f"numero {c['number']} : identifiant de manifeste non numerique "
                           f"({c['direct']!r})")
    groupes = set(numeros)
    for r in regions:
        if r["number"] not in groupes:
            erreurs.append(f"region {r['code']} rattachee au numero {r['number']} absent de CHANNELS")
    directs = {}
    for c in canaux:
        directs.setdefault(c["direct"], []).append(c)
    partages = {d: v for d, v in directs.items() if len(v) > 1}

    # 1bis. les drapeaux d'acces publies par le plan (`free_access`, `adult`) : la table embarquee
    # doit porter exactement ce que chaines.tsv a recu. Rappel : ces drapeaux ne sont PAS la regle
    # du cadenas dans l'application, qui suit le resultat de la licence (ChannelLauncherActivity).
    tsv = ROOT / "data" / "chaines.tsv"
    if tsv.exists():
        depuis_le_tsv = {}
        for ligne in tsv.read_text(encoding="utf-8").splitlines()[1:]:
            colonnes = ligne.split("\t")
            if len(colonnes) >= 10 and colonnes[0].isdigit():
                depuis_le_tsv[int(colonnes[0])] = tuple(colonnes[i] == "1" for i in (7, 8, 9))
        faux = [c["number"] for c in canaux
                if depuis_le_tsv.get(c["number"]) != tuple(c[k] for k in DRAPEAUX)]
        if faux:
            erreurs.append(f"drapeaux d'acces en desaccord entre chaines.tsv et ChannelData.kt "
                           f"pour {len(faux)} numeros : {faux[:8]}")
    payants = sum(1 for c in canaux if c["payant"])
    adultes = sum(1 for c in canaux if c["adulte"])
    canauxplus = [c for c in canaux if c["canalplus"]]

    # 2. les logos
    fichiers = {int(f.name.split("_")[1].split(".")[0]) for f in RES.glob("chain_*.*")}
    extension_inattendue = {f.name for f in RES.glob("chain_*.*")
                            if not (f.suffix == ".png" or f.suffix == ".jpg")}
    if extension_inattendue:
        erreurs.append(f"extensions inattendues pour des logos : {sorted(extension_inattendue)[:5]}")
    sans_logo = [c for c in canaux if c["number"] not in fichiers]
    orphelins = sorted(fichiers - set(numeros))
    if sans_logo:
        avertissements.append(f"{len(sans_logo)} numeros embarques sans logo (la carte reste "
                              f"lisible, ChannelLogos masque la case) : "
                              f"{[c['number'] for c in sans_logo[:12]]}"
                              + (" ..." if len(sans_logo) > 12 else ""))
    if orphelins:
        avertissements.append(f"{len(orphelins)} logos sans chaine dans la table : {orphelins[:12]}")

    # 3. resolution, comme ChannelMap (index « premier gagne » sur une table triee)
    par_nom, par_direct = {}, {}
    for c in canaux:
        par_nom.setdefault(normalize(c["name"]), c)
        par_direct.setdefault(c["direct"], c)
    for d, v in partages.items():
        gained = par_direct[d]
        if gained["number"] != min(x["number"] for x in v):
            erreurs.append(f"flux {d} (numeros {sorted(x['number'] for x in v)}) resout vers "
                           f"{gained['number']} au lieu du plus petit numero")
    for numero in wanted:
        cible = next((c for c in canaux if c["number"] == numero), None)
        if cible is None:
            erreurs.append(f"numero {numero} absent de la table")
            continue
        prefixe = [c for c in canaux if str(c["number"]).startswith(str(numero))]
        exact = next((c for c in prefixe if str(c["number"]) == str(numero)), None)
        par_nom_cible = par_nom.get(normalize(cible["name"]))
        print(f"  numero {numero}: {cible['name']} (direct {cible['direct']}) · "
              f"{len(prefixe)} choix a la saisie « {numero} », appui exact -> "
              f"{exact['number'] if exact else 'aucun'} · nom resout vers "
              f"{par_nom_cible['number'] if par_nom_cible else 'aucun'}")

    # 4. onglets du lanceur : reproduit ChannelLauncherActivity.buildTabs()
    #    (« Toutes les chaines », « Favoris », puis les categories a bandeau du plan).
    repartition = {}
    for c in canaux:
        repartition[c["category"]] = repartition.get(c["category"], 0) + 1
    ids = [c["id"] for c in categories]
    if len(set(ids)) != len(ids):
        erreurs.append("Category() en double dans ChannelData.CATEGORIES")
    sans_categorie = sorted(k for k in repartition if k not in set(ids))
    if sans_categorie:
        avertissements.append(f"categories de chaines absentes de CATEGORIES (visibles seulement "
                              f"dans l'onglet « Toutes les chaines ») : {sans_categorie}")
    bandeau = sorted([c for c in categories if c["tab"] >= 0], key=lambda c: c["tab"])
    hors_bandeau = sorted([c for c in categories if c["tab"] < 0], key=lambda c: c["id"])
    # Les categories hors bandeau n'ont pas d'onglet chez Free : leurs numeros doivent donc tous
    # etre atteignables par « Toutes les chaines » (la table entiere) et par la numeration tapee.
    hors = sum(repartition.get(c["id"], 0) for c in hors_bandeau)
    if hors and hors >= len(canaux):
        erreurs.append("toute la table serait hors bandeau : l'onglet « Toutes les chaines » "
                       "n'aurait aucun equivalent dans le bandeau du plan")
    onglets = [("Toutes les chaines", len(canaux))]
    for c in bandeau:
        if repartition.get(c["id"]):
            onglets.append((c["label"], repartition[c["id"]]))
    vides = [c["label"] for c in bandeau if not repartition.get(c["id"])]
    if vides:
        avertissements.append("categories a bandeau sans chaine embarquee (aucun onglet, volontaire "
                              "pour vod : les entrees vod ne sont pas des directs) : " + ", ".join(vides))
    if "Toutes les chaines" not in [o[0] for o in onglets]:
        erreurs.append("l'onglet « Toutes les chaines » serait vide : CHANNELS ne porte aucun numero")

    # 5. zapping Prog +/- : ChannelMap.zapOf + ChannelAccess.nonLisible, rejoues hors TV.
    par_numero = {c["number"]: c for c in canaux}
    ordre = sorted(par_numero)

    def non_lisible(c):
        return c["payant"] or c["canalplus"]

    def zap(de, delta):
        i = ordre.index(de)
        sautees = 0
        for _ in range(len(ordre)):
            i = (i + delta) % len(ordre)
            sautees += 1
            if not non_lisible(par_numero[ordre[i]]):
                return ordre[i], sautees - 1
        return None, sautees

    for numero in wanted or [1, 3, 6, 35, 50]:
        if numero not in par_numero:
            avertissements.append(f"numero {numero} absent de la table : zapping non rejouable")
            continue
        ligne = [f"zapping {numero} {par_numero[numero]['name']}"]
        for delta, nom in ((1, "Prog +"), (-1, "Prog -")):
            cible, sautees = zap(numero, delta)
            if cible is None:
                erreurs.append(f"zapping {numero} {nom} : aucun numero lisible autour")
            else:
                ligne.append(f"{nom} -> {cible} {par_numero[cible]['name']} ({sautees} sautees)")
        print(" · ".join(ligne))
    if not any(c["canalplus"] for c in canaux):
        erreurs.append("aucun drapeau canalplus dans la table : les chaines CANAL+ (44-49) "
                       "reviendraient zappables alors que license.oqee.net les refuse")
    hors_bande_canal = sorted({c["number"] for c in canauxplus} -
                              {44, 45, 46, 47, 48, 49, 157, 158, 159, 160, 242, 380})
    if hors_bande_canal:
        avertissements.append(f"numeros marques CANAL+ hors de la famille attendue du 07/12 : "
                              f"{hors_bande_canal}")

    if DIGIT_WINDOW not in open(LAUNCHER, encoding="utf-8").read():
        erreurs.append("DIGIT_WINDOW_MS introuvable : la numeration composee a change de nom")

    print(f"acces du plan : {payants} numeros hors acces libre (free_access: false), "
          f"{adultes} numeros adultes, {len(canauxplus)} numeros CANAL+ "
          f"({', '.join(str(c['number']) for c in canauxplus)}) — le cadenas de l'application vient "
          "du refus de licence, pas de ces drapeaux ; les CANAL+ ne sont pas cadenassee mais ne se "
          "lisent pas ici")
    print(f"table : {len(canaux)} numeros, {len(set(numeros))} uniques, {len(regions)} regions, "
          f"{len(directs)} flux distincts ({len(partages)} flux partages par deux numeros)")
    print("logos : " + f"{len(fichiers)} fichiers pour {len(numeros)} numeros")
    print("categories : " + ", ".join(f"{c} {repartition[c]}" for c in sorted(repartition)))
    pages = sum(1 + (n - 1) // PAGE_CARDS for _label, n in onglets)
    print("onglets : " + ", ".join(f"{label} {n}" for label, n in onglets))
    print(f"pages : {pages} pages de {PAGE_CARDS} cartes au total, "
          f"{1 + (len(canaux) - 1) // PAGE_CARDS} pour « Toutes les chaines »")
    print("bandeau du plan : " + ", ".join(f"{c['label']} {c['tab']}" for c in bandeau) +
          "  |  hors bandeau : " + ", ".join(f"{c['label']} {repartition.get(c['id'], 0)}"
                                             for c in hors_bandeau))
    for a in avertissements:
        print("ATTENTION : " + a)
    for e in erreurs:
        print("ERREUR : " + e)
    print("audit : " + ("OK" if not erreurs else f"{len(erreurs)} erreur(s)"))
    return 1 if erreurs else 0


if __name__ == "__main__":
    sys.exit(main())
