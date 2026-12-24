#!/usr/bin/env python3
"""Convert the Echap stalkerware-indicators YAML files into the compact TSV the app bundles.

Usage: build_ioc.py ioc.yaml watchware.yaml out.tsv
Source: https://github.com/AssoEchap/stalkerware-indicators (CC-BY 4.0)

Output columns: class (stalkerware|watchware)  name  kind (pkg|cert|domain|ip)  value
"""
import re
import sys

import yaml

# Public AOSP / example signing keys. Many harmless home-made ROM apps and samples use
# them, so matching on them would accuse innocent apps.
SHARED_CERTS = {
    "61ED377E85D386A8DFEE6B864BD85B0BFAA5AF81",  # AOSP testkey
    "A40DA80A59D170CAA950CF15C18C454D47A39B26",
    "27196E386B875E76ADF700E7EA84E4C6EEE33DFA",  # AOSP platform
    "B79DF4A82E90B57EA76525AB7037AB238A42F5D3",
    "5B368CFF2DA2686996BC95EAC190EAA4F5630FE5",  # AOSP shared
    "C8A2E9BCCF597C2FB6DC66BEE293FC13F2FC47EC",  # AOSP media
}


def clean(v):
    return re.sub(r"\s+", " ", str(v)).strip()


def main():
    ioc, watch, out = sys.argv[1:4]
    rows = set()
    for path, default in ((ioc, "stalkerware"), (watch, "watchware")):
        for e in yaml.safe_load(open(path, encoding="utf-8")):
            cls = e.get("type", default)
            name = clean(e["name"])
            for p in e.get("packages") or []:
                rows.add((cls, name, "pkg", clean(p)))
            for c in e.get("certificates") or []:
                c = clean(c).replace(":", "").upper()
                if re.fullmatch(r"[0-9A-F]{40}", c) and c not in SHARED_CERTS:
                    rows.add((cls, name, "cert", c))
            c2 = e.get("c2") or {}
            domains = (e.get("websites") or []) + (e.get("distribution") or []) + (c2.get("domains") or [])
            for d in domains:
                d = clean(d).lower().rstrip(".")
                if re.fullmatch(r"[a-z0-9.-]+\.[a-z0-9-]{2,}", d):
                    rows.add((cls, name, "domain", d))
            for ip in c2.get("ips") or []:
                rows.add((cls, name, "ip", clean(ip)))
    with open(out, "w", encoding="utf-8") as f:
        for r in sorted(rows):
            f.write("\t".join(r) + "\n")
    kinds = {}
    for r in rows:
        kinds[r[2]] = kinds.get(r[2], 0) + 1
    print(len(rows), "rows", kinds)


if __name__ == "__main__":
    main()
