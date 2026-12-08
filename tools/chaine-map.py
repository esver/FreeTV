#!/usr/bin/env python3
# Copyright (C) 2026 esver
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Ce script fait partie de Free TV : logiciel libre redistribuable et modifiable
# selon la licence Publique Generale GNU (version 3 ou, au choix, version posterieure).
# Texte integral dans le fichier LICENSE.
"""Cartographie des chaines de Free TV depuis l'API deja utilisee par tv.free.fr.

Mesure (hors TV, sans jeton) : https://api.oqee.net/api/v7/service_plan repond en clair
et porte toute la liste : channels[channel_id] = {name, freebox_id, streams.dash.id, ...}
et channel_list = [{number, type, channel_id}]. L'identifiant du manifeste de direct est
`streams.dash.id` : https://api-proxad.oqee.net/playlist/v1/live/<id>/1/live.mpd.
(Exemple : TF1 -> id OQEE 536, direct 612 ; M6 -> id OQEE 537, direct 613.)

Mesure (plan du 2026-11-06) : le numero 3 n'est pas une entree `channel` mais une entree
`regional_channel` : channel_id 271 (France 3, flux dash 202) et `regional_channel` = {FR-A..FR-X}
vers les identifiants OQEE des chaines regionales. La table embarquee garde le groupe (numero 3,
flux national) et embarque la liste des regions : l'application remplace le groupe par la region
choisie (SyncStore), sans jamais toucher aux numeros.

Mesure (plan du 2026-11-06, revue le 07/12) : les entrees `vod`, `fast`, `mosaic`,
`test_channel` et `test_fast` ne sont pas des directs jouables — soit aucun flux dash, soit un
manifeste vide (mesure du 07/12 : flux 1613 Free Cine et 1454 Prime Video repondent 200 avec un
corps nul). Elles restent donc hors de la table embarquee.

Mesure (07/12) : un meme canal porte parfois deux numeros du plan (CANAL+Box Office au 45 et au
157, CANAL+Grand Ecran au 46 et au 158). La table suit le plan et garde le plus petit numero.

Mesure (07/12) sur le plan du 07/12 : la cle `free_access` n'est publiee que lorsqu'elle est
fausse (409 entrees, toutes a `false`) et `adult` n'apparait que sur les chaines pour adultes
(32 entrees). `channels_default.free_access` vaut true : une entree SANS cle `free_access` est
donc libre (538 entrees, dont Disney Channel au 50). Le lanceur s'en sert pour afficher un
cadenas, comme le fait l'application Free (`ep=sf??dr.free_access`, `bf=!(ep||ln(...))`,
champ `isLocked` du modele Channel). Mesure sur la BRAVIA (07/12) : ces drapeaux ne decident pas
de l'acces reel de ce compte — Love Nature (555, `free_access` faux) joue, OCS (162) recoit un
refus de licence `need_subscription`. Le cadenas reste donc une indication, corrigee par le
resultat de la licence (voir SyncStore.licenceOk).

Mesure (07/12, 23:52 et 23:54, journal IA/logs/tv-44-licence-refusee-2352.log) : les 10 entrees
`from_canalplus: true` du plan (40 CANAL+, 42/240, 43/241, 44-49, 157-160, 380 — CANAL+SERIES
sans numero) ne passent PAS par la licence DASH de Free. Zappees sur la BRAVIA, les six qui ont
un flux dash (44 CANAL+Sport, 45 Box Office, 46 Grand Ecran, 47 Cinema(s), 48 Docs, 49 kids)
rec(o)it toutes `success:false, error.code:"invalid_request" — bad request 2` en ~0,5 s (HTTP 200,
corps de 0 octet), pendant que 35 Eurosport 1 et 50 Disney Channel recoivent une cle
`PlayAllowed=True`. Le bundle web ne les lit pas lui non plus via `license.oqee.net` : pour une
chaine `from_canalplus` il monte un lecteur CANAL+ dans une iframe (`contentWindow.postMessage`,
`canalplus_id` rapproche de `auth.tvRights.payload.canal_rights.channels`, jeton
`ia(cd + ifc)`) — donc un droit CANAL+ separateur, que `rights.packs`/`rights.channels` ne disent
pas. D'ou le drapeau `canalplus` embarque : ces chaines sont marquees a part et sautees par le
zapping, au lieu d'etre presentees comme lisibles.

Produit :
  IA/data/chaines.tsv                              toutes les entrees numerotees avec un flux dash
  IA/freetv-webview/app/src/main/java/local/freetvwebview/ChannelData.kt
                                                   table embarquee (tous les numeros) + regions

Usage :
  python3 IA/tools/chaine-map.py                (telecharge le plan)
  python3 IA/tools/chaine-map.py plan.json      (relit un plan deja enregistre)
  MAX_NUMERO=90 python3 IA/tools/chaine-map.py  (ramener la table aux numeros de la TNT)
"""
import json
import os
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TSV = ROOT / "data" / "chaines.tsv"
KT = ROOT / "freetv-webview" / "app" / "src" / "main" / "java" / "local" / "freetvwebview" / "ChannelData.kt"
ENDPOINT = "https://api.oqee.net/api/v7/service_plan"
# 0 (defaut) = tous les numeros du plan. MAX_NUMERO=90 ramene la table aux numeros de la TNT.
MAX_NUMERO = int(os.environ.get("MAX_NUMERO", "0")) or None


def load_plan():
    if len(sys.argv) > 1:
        return json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    request = urllib.request.Request(ENDPOINT, headers={"User-Agent": "freetv-bravia/1.0"})
    with urllib.request.urlopen(request, timeout=30) as answer:
        return json.loads(answer.read().decode("utf-8"))


def rows(plan):
    """Une ligne par numero du plan : un canal peut etre annonce a deux numeros (mesure 07/12)."""
    result = plan.get("result") or {}
    channels = result.get("channels") or {}
    groups = {}
    for entry in result.get("channel_list") or []:
        if entry.get("type") == "regional_channel" and isinstance(entry.get("number"), int):
            groups[entry["number"]] = dict(entry.get("regional_channel") or {})
    result["__groups"] = groups
    out = []
    for entry in result.get("channel_list") or []:
        if entry.get("type") not in ("channel", "regional_channel"):
            continue
        number = entry.get("number")
        if not isinstance(number, int):
            continue
        if MAX_NUMERO is not None and number > MAX_NUMERO:
            continue
        channel_id = entry.get("channel_id")
        channel = channels.get(str(channel_id)) or {}
        direct = ((channel.get("streams") or {}).get("dash") or {}).get("id")
        if not direct:
            continue
        out.append({
            "number": number,
            "name": channel.get("name") or "",
            "direct": str(direct),
            "oqee": str(channel_id),
            "category": channel.get("category_id") or "-",
            # couleur et logo : ce que l'interface de Free utilise deja (see IA/tools/logos-tv.py)
            "color": channel.get("color") or "#1F6FB2",
            "icon": channel.get("icon_dark") or channel.get("icon_light") or "",
            # Cles d'acces du plan : voir la mesure 07/12 du docstring.
            "payant": channel.get("free_access") is False,
            "adulte": bool(channel.get("adult")),
            # Le plan marque aussi les chaines du groupe CANAL+ (10 entrees du 07/12) : elles ne
            # sont pas licenciees par license.oqee.net (mesure ci-dessus) mais par CANAL+.
            "canalplus": bool(channel.get("from_canalplus")),
        })
    out.sort(key=lambda row: (row["number"], row["name"]))
    return out


def category_rows(plan):
    """Categories annoncees par le plan (`channels_categories`) : libelle officiel, rang d'onglet."""
    out = []
    for entry in plan.get("result", {}).get("channels_categories") or []:
        ident = entry.get("id")
        libelle = entry.get("name") or ident
        if not ident:
            continue
        out.append({"id": ident, "label": libelle, "tab": entry.get("order_in_channel_tab")})
    out.sort(key=lambda row: (99 if not isinstance(row["tab"], int) or row["tab"] < 0 else row["tab"],
                              row["label"]))
    return out


def region_rows(plan):
    """Regions des numeros regionaux : (numero du groupe, code, nom, direct, oqee), dans l'ordre des codes."""
    result = plan.get("result") or {}
    channels = result.get("channels") or {}
    out = []
    for number, mapping in sorted((result.get("__groups") or {}).items()):
        for code, channel_id in sorted(mapping.items()):
            channel = channels.get(str(channel_id))
            if not channel:
                continue
            direct = ((channel.get("streams") or {}).get("dash") or {}).get("id")
            if not direct:
                continue
            out.append({"number": number, "code": code, "name": channel.get("name") or code,
                        "direct": str(direct), "oqee": str(channel_id)})
    return out


def write_tsv(rows):
    TSV.parent.mkdir(parents=True, exist_ok=True)
    lines = ["# numero  nom  id_direct  id_oqee  categorie  couleur  logo  payant  adulte  "
             "canalplus   (genere par IA/tools/chaine-map.py)"]
    for row in rows:
        number = row["number"] if row["number"] is not None else "-"
        lines.append(f"{number}\t{row['name']}\t{row['direct']}\t{row['oqee']}\t{row['category']}"
                     f"\t{row['color']}\t{row['icon']}\t{int(row['payant'])}\t{int(row['adulte'])}"
                     f"\t{int(row['canalplus'])}")
    TSV.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return len(rows)


def write_kotlin(rows, regions, categories):
    limite = "numero <= %d" % MAX_NUMERO if MAX_NUMERO else "tous les numeros du plan"
    nb_canal = sum(1 for row in rows if row["canalplus"])
    body = []
    for row in rows:
        name = row["name"].replace('"', "'")
        color = row["color"] if row["color"].startswith("#") else "#1F6FB2"
        # Les drapeaux sont ecrits NOMMES : la version positionnelle precedente obligeait a
        # recopier `payant` des qu'un drapeau plus lointain etait vrai (piege deja vecue).
        drapeaux = [f'{cle} = true' for cle in ("payant", "adulte", "canalplus") if row[cle]]
        suffixe = (", " + ", ".join(drapeaux)) if drapeaux else ""
        body.append(f'        Channel({row["number"]}, "{name}", "{row["direct"]}", '
                    f'"{row["oqee"]}", "{row["category"]}", "{color}"{suffixe}),')
    category_body = []
    for category in categories:
        label = category["label"].replace('"', "'")
        tab = category["tab"] if isinstance(category["tab"], int) else -1
        category_body.append(f'        Category("{category["id"]}", "{label}", {tab}),')

    region_body = []
    for region in regions:
        name = region["name"].replace('"', "'")
        region_body.append(f'        Region({region["number"]}, "{region["code"]}", "{name}", '
                           f'"{region["direct"]}", "{region["oqee"]}"),')
    source = f"""/**\n * Ce fichier fait partie de Free TV, lecteur du direct pour teleiseurs Android anciens.\n * Copyright (C) 2026 esver\n * SPDX-License-Identifier: GPL-3.0-or-later\n *\n * Ce programme est un logiciel libre : vous pouvez le redistribuer et/ou le modifier\n * selon les termes de la licence Publique Generale GNU (version 3 ou, au choix,\n * version posterieure). Le texte integral est dans le fichier LICENSE.\n */\npackage local.freetvwebview\n
/**
 * Table des chaines de Free TV embarquee dans l'application.
 * GENEREE PAR IA/tools/chaine-map.py (API publique api/v7/service_plan) : ne pas editer a la main.
 *
 * `direct` : identifiant du manifeste,
 *            https://api-proxad.oqee.net/playlist/v1/live/<direct>/1/live.mpd
 * `oqee`   : identifiant de chaine utilise par l'EPG et les URL de page tv.free.fr.
 * `color`  : couleur d'accent annoncee par le plan de service (utilisee par l'interface).
 * `payant` : le plan publie `free_access: false` (409 entrees) — l'application Free affiche alors
 *            un cadenas sur la carte. Ce n'est pas une preuve pour ce compte : voir la licence.
 * `adulte` : le plan publie `adult: true` (32 entrees, dont le numero 801 Playboy TV).
 * `canalplus` : le plan publie `from_canalplus: true` (10 entrees du 07/12, dont 44-49). Ces
 *               chaines ne sont pas licenciees par `license.oqee.net` (refus `invalid_request`
 *               mesure du 07/12) : le web de Free les lit dans un lecteur CANAL+ separateur.
 *               Elles sont donc marquees a part et sautees par le zapping (ChannelAccess).
 * Le logo n'est pas dans cette table : il est embarque en ressource (chain_<numero>.png,
 * voir IA/tools/logos-tv.py) et retrouve par ChannelLogos.resOf.
 * Toutes les entrees numerotees du plan avec un flux DASH de direct sont embarquees
 * ({limite}). Un flux annonce a deux numeros du plan (mesure : AB1 au 52 et au 136) est embarque
 * sous chacun de ses numeros, comme sur tv.free.fr ; la resolution par identifiant de manifeste
 * garde le plus petit numero (ChannelMap.byDirect).
 */
object ChannelData {{

    class Channel(val number: Int, val name: String, val direct: String, val oqee: String,
                  val category: String, val color: String = "#1F6FB2",
                  val payant: Boolean = false, val adulte: Boolean = false,
                  val canalplus: Boolean = false) {{
        fun describe(): String =
            "$number $name (direct $direct, oqee $oqee, $category)"
    }}

    /**
     * Numeros que le plan embarque marques `from_canalplus` ({nb_canal} entrees). Ces flux ne sont
     * pas licencies par `license.oqee.net` : le zapping les saute (`ChannelAccess`) et les menages
     * ne les traitent pas comme des chaines ordinaires (`SyncStore.nettoyerPreuvesCanal`). La table
     * les publie elle-meme pour rester complete apres regeneration : `SyncStore` s'en sert.
     */
    val NUMEROS_CANAL: Set<Int> by lazy {{
        CHANNELS.filter {{ it.canalplus }}.map {{ it.number }}.toSet()
    }}

    val CHANNELS: List<Channel> = listOf(
{chr(10).join(body)}
    )

    /**
     * Categories annoncees par le plan (`channels_categories`) : `label` est le nom que Free
     * affiche, `tab` son rang d'onglet (-1 = hors onglet, en queue). Le lanceur commence par la
     * generaliste puis suit ce rang : les 690 numeros du plan ne tiennent pas dans une seule
     * section (mesure 07/12 : 306 numeros sont en categorie `foreigner`).
     */
    class Category(val id: String, val label: String, val tab: Int)

    val CATEGORIES: List<Category> = listOf(
{chr(10).join(category_body)}
    )

    /**
     * Regions d'un numero `regional_channel` du plan (mesure : le numero 3 France 3, code FR-A..FR-X).
     * `code` est la cle du plan, `name` le nom de la chaine regionale, `direct` son identifiant
     * de manifeste. Le groupe lui-meme reste dans CHANNELS (flux national) : ChannelMap applique
     * la region choisie par l'utilisateur par-dessus le groupe.
     */
    class Region(val number: Int, val code: String, val name: String, val direct: String,
                 val oqee: String) {{
        fun describe(): String =
            "$number $code $name (direct $direct, oqee $oqee)"
    }}

    val REGIONS: List<Region> = listOf(
{chr(10).join(region_body)}
    )
}}
"""
    KT.write_text(source, encoding="utf-8")
    return len(body)


def main():
    plan = load_plan()
    entries = rows(plan)
    total = write_tsv(entries)
    regions = region_rows(plan)
    categories = category_rows(plan)
    embedded = write_kotlin(entries, regions, categories)
    print(f"{total} chaines avec un flux dash -> {TSV}")
    print(f"{embedded} chaines principales -> {KT}")
    print(f"{len(categories)} categories du plan embarquees : "
          + ", ".join(f"{c['label']}({c['tab']})" for c in categories))
    print(f"{len(regions)} regions regionales embarquees : "
          + ", ".join(sorted({f"numéro {r['number']}" for r in regions})))
    for region in regions[:6]:
        print(f"  {region['number']} {region['code']} {region['name']} direct={region['direct']}")
    for row in entries[:12]:
        print(f"  {row['number']} {row['name']} direct={row['direct']} oqee={row['oqee']} "
              f"couleur={row['color']}")


if __name__ == "__main__":
    main()
