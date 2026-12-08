#!/usr/bin/env python3
# Copyright (C) 2026 esver
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Ce script fait partie de Free TV : logiciel libre redistribuable et modifiable
# selon la licence Publique Generale GNU (version 3 ou, au choix, version posterieure).
# Texte integral dans le fichier LICENSE.
"""Embarquer les logos officiels des chaines de Free TV dans l'application.

Le plan de service (api/v7/service_plan) donne deja `icon_dark` pour chaque chaine, sur le CDN
public img*.oqee.net avec une largeur parametriable (`w%d`). Ces images sont celles que Free
affiche lui-meme : l'interface est donc identique sans rien inventer.

Les images sont enregistrees en `res/drawable-nodpi/chain_<numero>.png` (ou `.jpg` quand le CDN
renvoie une JPEG : mesuré, TF1, TMC, CNews, CStar et Téva sont en JPEG 128x47, les autres en
PNG 128x128). Largeur 128 px : la taille d'une carte sur un ecran 720p. Elles sont relues par
ChannelLogos.resOf(numero), qui s'en moque de l'extension.

Le plafond de numeros a suivi : la table embarquee porte desormais les numeros a trois et
quatre chiffres du plan (mesure 07/12 : 690 numeros).

Reprise sur l'existant : le script ne retélécharge pas tout a chaque passage. Il tient un
manifest d'empreintes (`data/logos-empreintes.json`, ignore par le git) qui enregistre pour
chaque chaine l'URL demandee, la taille, le sha256 et la largeur reellement telecharges. Une
image n'est reprise que si une raison objective la justifie :

  nouveau          aucune image en place pour ce numero
  largeur          la largeur reclamee a change (LARGEUR=...) ou ne convient pas au fichier en place
  plan a change    le plan de service pointe vers une autre URL : Free a remplace le logo
  fichier modifie  le sha256 du fichier en place n'est plus celui du telechargement d'origine
  force            FORCE=1

Un arbre de developpement deja peuple est enregistre dans le manifest sans etre retélécharge
(la premiere relance coute donc 0 octet), sauf si sa largeur ne convient plus. Le plan de
service n'est relu que si la table `data/chaines.tsv` manque, ou si on lui passe un plan en
parametre : c'est `tools/chaine-map.py` (ou `TABLE=1`) qui amene les nouvelles chaines.

Usage :
  python3 IA/tools/logos-tv.py                    (table embarquee, puis logos manquants)
  python3 IA/tools/logos-tv.py plan.json          (relit un plan deja enregistre)
  LARGEUR=96 python3 IA/tools/logos-tv.py         (autres largeurs : 96, 128, 160)
  FORCE=1 python3 IA/tools/logos-tv.py            (retelecharger tout ce qui est en place)
  MENAGE=1 python3 IA/tools/logos-tv.py           (supprimer les logos d'une chaine sortie du plan)
  PARALLELE=1 python3 IA/tools/logos-tv.py        (un telechargement a la fois, 8 par defaut)
  VERBOSE=1 python3 IA/tools/logos-tv.py          (une ligne par logo, sinon resume seul)
"""
import concurrent.futures
import hashlib
import json
import os
import re
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TSV = ROOT / "data" / "chaines.tsv"
MANIFESTE = ROOT / "data" / "logos-empreintes.json"
RES = ROOT / "freetv-webview" / "app" / "src" / "main" / "res" / "drawable-nodpi"
ENDPOINT = "https://api.oqee.net/api/v7/service_plan"
LARGEUR = int(os.environ.get("LARGEUR", "128"))
# Telechargements en parallelle : le reseau est ce qu'il y a de plus lent (mesure 08/12 : ~3 s par
# logo a l'unite, 34 logos en 26,8 s a huit, soit ~9 min pour les 690 au lieu de ~35 min).
# PARALLELE=1 revient a un par un, ce qui est plus lisible pour un banc.
PARALLELE = max(1, int(os.environ.get("PARALLELE", "8")))
# 0 (defaut) = tous les numeros embarques. MAX_NUMERO=90 limite aux numeros de la TNT.
MAX_NUMERO = int(os.environ.get("MAX_NUMERO", "0")) or None

JPEG_SOF = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}


def icons_from_tsv():
    """numero -> (nom, url d'icone) depuis la table generee par chaine-map.py."""
    out = {}
    for line in TSV.read_text(encoding="utf-8").splitlines():
        if line.startswith("#") or not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) < 7:
            continue
        number, name, _direct, _oqee, _category, _color, icon = parts[:7]
        if not number.isdigit():
            continue
        if MAX_NUMERO is not None and int(number) > MAX_NUMERO:
            continue
        if icon:
            out[int(number)] = (name, icon)
    return out


def icons_from_plan(path):
    plan = json.loads(Path(path).read_text(encoding="utf-8")).get("result") or {}
    numbering = {}
    for entry in plan.get("channel_list") or []:
        if entry.get("type") not in ("channel", "regional_channel"):
            continue
        numbering.setdefault(str(entry.get("channel_id")), entry.get("number"))
    out = {}
    for channel_id, channel in (plan.get("channels") or {}).items():
        number = numbering.get(str(channel_id))
        icon = channel.get("icon_dark") or channel.get("icon_light")
        if isinstance(number, int) and icon and (MAX_NUMERO is None or number <= MAX_NUMERO):
            out[number] = (channel.get("name") or "", icon)
    return out


def fetch(url, timeout=30):
    request = urllib.request.Request(url, headers={"User-Agent": "freetv-bravia/1.0"})
    with urllib.request.urlopen(request, timeout=timeout) as answer:
        return answer.read()


def dimensions(data):
    """Largeur/hauteur reelles d'un PNG ou d'une JPEG, sans dependance exterieure.

    Sert a savoir si une image deja en place a la largeur reclamee : la tete du fichier le dit,
    inutile de relire le CDN pour ca.
    """
    if data.startswith(b"\x89PNG") and len(data) >= 24:
        return int.from_bytes(data[16:20], "big"), int.from_bytes(data[20:24], "big")
    if data.startswith(b"\xff\xd8"):
        index = 2
        while index + 9 < len(data):
            if data[index] != 0xFF:
                index += 1
                continue
            marker = data[index + 1]
            if marker in (0x01, 0xD8, 0xD9) or 0xD0 <= marker <= 0xD7:
                index += 2
                continue
            if marker in JPEG_SOF:
                hauteur = int.from_bytes(data[index + 5:index + 7], "big")
                largeur = int.from_bytes(data[index + 7:index + 9], "big")
                return largeur, hauteur
            index += 2 + int.from_bytes(data[index + 2:index + 4], "big")
    return None


def extension_de(data):
    if data.startswith(b"\x89PNG"):
        return "png"
    if data.startswith(b"\xff\xd8"):
        return "jpg"
    return None


def charger_manifeste():
    if not MANIFESTE.exists():
        return {}
    try:
        brut = json.loads(MANIFESTE.read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001 - un manifeste illisible se reconstruit, ce n'est pas critique
        return {}
    if not isinstance(brut, dict):
        return {}
    entrees = {}
    for cle, valeur in brut.items():
        if not isinstance(valeur, dict):
            continue
        # Un manifeste ecrit avant la cle `demandee` : la largeur est dans l'URL (`.../w128`).
        if valeur.get("demandee") is None:
            valeur["demandee"] = largeur_url(valeur.get("url") or "") or valeur.get("largeur")
        entrees[str(cle)] = valeur
    return entrees


def largeur_url(url):
    trouvee = re.search(r"/w(\d+)", url)
    return int(trouvee.group(1)) if trouvee else None


def enregistrer_manifeste(manifeste):
    MANIFESTE.parent.mkdir(parents=True, exist_ok=True)
    temporaires = sorted(manifeste, key=lambda cle: int(cle) if cle.isdigit() else 0)
    contenu = {cle: manifeste[cle] for cle in temporaires}
    provisoire = MANIFESTE.with_suffix(".json.tmp")
    provisoire.write_text(json.dumps(contenu, ensure_ascii=False, indent=1, sort_keys=True) + "\n",
                          encoding="utf-8")
    provisoire.replace(MANIFESTE)


def entree(url, data, fichier):
    """Ce que le manifeste retient d'un telechargement.

    `demandee` est la largeur reclamee au CDN (`w%d`), `largeur` celle de l'image recue : le CDN
    arrive a repondre plus petit que demande (mesure 08/12, Al Aoula International : 99 px pour
    w128). Comparer la valeur demandee, sinon ces-la rechargent a chaque passage.
    """
    taille = dimensions(data)
    return {
        "url": url,
        "sha256": hashlib.sha256(data).hexdigest(),
        "demandee": LARGEUR,
        "largeur": taille[0] if taille else None,
        "hauteur": taille[1] if taille else None,
        "taille": len(data),
        "fichier": fichier,
        "recupere_le": time.strftime("%Y-%m-%dT%H:%M:%S"),
    }


# Les raisons de retélécharger, et donc les cases du resume.
MOTIFS = ("nouveau", "largeur", "plan a change", "fichier modifie", "force")


def main():
    icons = icons_from_tsv()
    if not icons and len(sys.argv) > 1:
        icons = icons_from_plan(sys.argv[1])
    if not icons:
        plan_path = Path("/tmp/plan-service.json")
        plan_path.write_bytes(fetch(ENDPOINT))
        icons = icons_from_plan(plan_path)

    RES.mkdir(parents=True, exist_ok=True)
    manifeste = charger_manifeste()
    force = os.environ.get("FORCE") == "1"
    verbose = bool(os.environ.get("VERBOSE"))
    compte = {motif: 0 for motif in MOTIFS}
    telecharges = 0
    a_jour = 0
    enregistres = 0
    missing = []

    a_reprendre = []
    for number, (name, template) in sorted(icons.items()):
        cle = str(number)
        url = template.replace("%d", str(LARGEUR))
        en_place = sorted(RES.glob(f"chain_{number}.*"))
        image = en_place[0] if en_place else None
        empreinte = manifeste.get(cle)
        motif = None

        if force:
            motif = "force"
        elif image is None:
            motif = "nouveau"
        else:
            octets = image.read_bytes()
            largeur_en_place = (dimensions(octets) or (None,))[0]
            if empreinte is None:
                # Arbre deja peuple avant le manifeste : on le note sans retélécharger.
                if largeur_en_place is not None and largeur_en_place != LARGEUR:
                    motif = "largeur"
                else:
                    enregistres += 1
                    manifeste[cle] = entree(url, octets, image.name)
                    if verbose:
                        print(f"  {number:>4} {name[:28]:<28} deja en place, enregistre sans telecharger")
                    continue
            elif empreinte.get("demandee", empreinte.get("largeur")) != LARGEUR:
                motif = "largeur"
            elif hashlib.sha256(octets).hexdigest() != empreinte.get("sha256"):
                motif = "fichier modifie"
            elif empreinte.get("url") != url:
                motif = "plan a change"

        if motif is None:
            a_jour += 1
        else:
            a_reprendre.append((number, name, url, motif, en_place))

    # Deux temps : decider (tout local, 0,2 s pour 690 numeros), puis recuperer. `map` rend les
    # resultats dans l'ordre des numeros, donc le resume est deterministe et l'ecriture des fichiers
    # comme du manifeste reste dans le fil principal.
    def recuperer(item):
        numero, _nom, url, _motif, _en_place = item
        try:
            return item, fetch(url), None
        except Exception as error:  # noqa: BLE001 - un logo manquant n'arrete pas le banc
            return item, None, error.__class__.__name__

    with concurrent.futures.ThreadPoolExecutor(max_workers=PARALLELE) as fil:
        for item, data, erreur in fil.map(recuperer, a_reprendre):
            numero, nom, url, motif, en_place = item
            if erreur:
                missing.append(f"{numero} {nom} ({erreur})")
                continue
            extension = extension_de(data)
            if extension is None:
                missing.append(f"{numero} {nom} (format inattendu)")
                continue
            # Un logo deja telecharge dans l'autre format serait embarque deux fois.
            for previous in en_place:
                previous.unlink()
            target = RES / f"chain_{numero}.{extension}"
            target.write_bytes(data)
            manifeste[str(numero)] = entree(url, data, target.name)
            telecharges += 1
            compte[motif] += 1
            if verbose:
                print(f"  {numero:>4} {nom[:28]:<28} {len(data) / 1024:5.1f} ko  {motif:<18} -> {target.name}")

    # Logos orphelins : une chaine sortie du plan laisse son image dans les ressources. Seulement
    # avec la table complete, sinon MAX_NUMERO ferait passer tout le reste pour des orphelins.
    orphelins = []
    if MAX_NUMERO is None:
        for fichier in sorted(RES.glob("chain_*")):
            numero = fichier.name.split("_", 1)[1].split(".", 1)[0]
            if numero.isdigit() and int(numero) not in icons:
                orphelins.append(fichier)
        for cle in list(manifeste):
            if not cle.isdigit() or int(cle) not in icons:
                manifeste.pop(cle)
    if orphelins and os.environ.get("MENAGE") == "1":
        for fichier in orphelins:
            fichier.unlink()
        print(f"menage : {len(orphelins)} logos de chaines sorties du plan supprimes")

    enregistrer_manifeste(manifeste)
    total = sum(f.stat().st_size for f in RES.glob("chain_*"))
    repris = telecharges - compte.get("nouveau", 0)
    detail = ", ".join(f"{v} {c}" for c, v in sorted(compte.items()) if c != "nouveau" and v)
    mis_a_jour = f"{repris} mis a jour ({detail})" if repris else "0 mis a jour"
    print(f"{compte['nouveau']} nouveaux, {mis_a_jour}, {a_jour} a jour, "
          f"{enregistres} enregistres sans telechargement, {len(missing)} manquants, "
          f"{len(orphelins)} orphelins ({total / 1024 / 1024:.2f} Mo au total, largeur {LARGEUR} px)")
    print(f"  -> {RES}")
    print(f"  manifeste : {MANIFESTE.relative_to(ROOT)}")
    if missing:
        print("manquants : " + ", ".join(missing))
    if orphelins and os.environ.get("MENAGE") != "1":
        numbers = ", ".join(f.name.split("_", 1)[1].split(".", 1)[0] for f in orphelins[:20])
        print(f"orphelins : {numbers} (MENAGE=1 pour les supprimer)")


if __name__ == "__main__":
    main()
