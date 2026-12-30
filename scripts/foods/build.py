#!/usr/bin/env python3
"""Hazır yemek listesini (foods.txt, recipes.txt) SQL INSERT'lerine çevirir.

    python3 scripts/foods/build.py [SR_LEGACY_CSV_KLASORU] > cikti.sql   # USDA ve tarifler (V47)
    python3 scripts/foods/build.py turkomp > cikti.sql                   # TürKomp (V48), ayrı tutulur ki tek başına çıkarılabilsin

Değerler usda-values.csv'den okunur (yalnızca kullanılan kayıtlar). Listeye yeni FDC no eklenince USDA FoodData Central
"SR Legacy" CSV klasörü verilir ve dosya yenilenir. Yemek kimliği addan üretilir: adı değişen yemek yeni yemek sayılır.
Uygulanmış migrasyon değiştirilmez; sonraki eklemeler yeni bir migrasyona yazılır.
"""
import csv
import sys
import uuid
from pathlib import Path

HERE = Path(__file__).parent
NS = uuid.UUID("6f1f6b0e-0b6e-4b53-9a57-5a2f0c1d7e10")
NUTRIENTS = {"1008": "kcal", "1003": "protein_g", "1005": "carb_g", "1004": "fat_g"}
FIELDS = list(NUTRIENTS.values())
INGREDIENTS = {
    "kırmızı mercimek": "174284", "yeşil mercimek": "172420", "bulgur": "170688", "pirinç": "168877", "un": "168894",
    "irmik": "169715", "nişasta": "169698", "kuru makarna": "169736", "haşlanmış makarna": "169737", "yufka": "172791",
    "ekmek": "174924", "pide": "174915", "soğan": "170000", "havuç": "170393", "domates": "170457", "salça": "170459",
    "biber": "170427", "patlıcan": "169228", "kabak": "169291", "çiğ patates": "170026", "taze fasulye": "169961",
    "pırasa": "169246", "bamya": "169260", "ıspanak": "168462", "beyaz lahana": "169975", "asma yaprağı": "168575",
    "marul": "169247", "salatalık": "168409", "maydanoz": "170416", "limon suyu": "167747",
    "haşlanmış kuru fasulye": "175203", "haşlanmış nohut": "173757", "haşlanmış barbunya": "175194",
    "çiğ kıyma": "171796", "kuşbaşı dana": "171206", "çiğ tavuk göğsü": "171077", "et döner": "172544", "sucuk": "174582",
    "yumurta": "171287", "süt": "171265", "yoğurt": "171284", "beyaz peynir": "173420", "kaşar peyniri": "171241",
    "tereyağı": "173410", "zeytinyağı": "171413", "ayçiçek yağı": "171025", "şeker": "169655", "tahin": "170189", "ceviz": "170187",
}


def rows(name):
    category = None
    for line in (HERE / name).read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("["):
            category = line[1:-1]
        else:
            yield category, line.split("|")


def pairs(text):
    return [(k.strip(), float(v)) for k, v in (p.rsplit("=", 1) for p in text.split(";"))]


def refresh(folder, ids):
    def read(name):
        return csv.DictReader(open(Path(folder) / name, encoding="utf-8"))
    values = {r["fdc_id"]: {"description": r["description"]} for r in read("food.csv") if r["fdc_id"] in ids}
    for r in read("food_nutrient.csv"):
        if r["fdc_id"] in values and r["nutrient_id"] in NUTRIENTS:
            values[r["fdc_id"]][NUTRIENTS[r["nutrient_id"]]] = r["amount"]
    with open(HERE / "usda-values.csv", "w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, ["fdc_id", "description", *FIELDS], lineterminator="\n")
        w.writeheader()
        for i in sorted(values):
            w.writerow({"fdc_id": i, **values[i]})


def turkomp():
    """Listede olan yemeğin değerini değiştirir, olmayanı ekler."""
    existing = {r[0] for _, r in rows("foods.txt")}
    values = {r["id"]: r for r in csv.DictReader(open(HERE / "turkomp-values.csv", encoding="utf-8"))}
    foods, portions = [], []
    for category, (name, tid, portion_text) in rows("turkomp.txt"):
        v = values[tid]
        nums = [f"{float(v[k]):.1f}" for k in FIELDS]
        ref = f"TürKomp {tid}: {v['description']}"
        fid = uuid.uuid5(NS, name)
        if name in existing:
            sets = ", ".join(f"{k} = {n}" for k, n in zip(FIELDS, nums))
            print(f"UPDATE foods SET {sets}, source = 'turkomp', source_ref = '{ref}' WHERE id = '{fid}'; -- {name}")
            continue
        foods.append(f"    ('{fid}', '{name}', '{category}', {', '.join(nums)}, 'turkomp', '{ref}')")
        for i, (label, grams) in enumerate(pairs(portion_text)):
            portions.append(f"    ('{uuid.uuid5(NS, name + label)}', '{fid}', '{label}', {grams:g}, {i})")
    print("\nINSERT INTO foods (id, name, category, kcal, protein_g, carb_g, fat_g, source, source_ref) VALUES")
    print(",\n".join(foods) + ";\n\nINSERT INTO food_portions (id, food_id, label, grams, position) VALUES")
    print(",\n".join(portions) + ";")


def main():
    if sys.argv[1:] == ["turkomp"]:
        return turkomp()
    direct, recipes = list(rows("foods.txt")), list(rows("recipes.txt"))
    ids = {r[1].lstrip("~") for _, r in direct} | set(INGREDIENTS.values())
    if len(sys.argv) > 1:
        refresh(sys.argv[1], ids)
    usda = {r["fdc_id"]: [float(r[k]) for k in FIELDS] for r in csv.DictReader(open(HERE / "usda-values.csv", encoding="utf-8"))}
    missing = ids - usda.keys()
    if missing:
        sys.exit(f"USDA değeri yok: {sorted(missing)}")

    foods, portions, seen = [], [], set()

    def add(name, category, values, source, ref, portion_text):
        if name in seen:
            sys.exit(f"Yinelenen yemek: {name}")
        seen.add(name)
        if values[0] > 900 or sum(values[1:]) > 101:
            sys.exit(f"Geçersiz değer: {name} {values}")
        fid = uuid.uuid5(NS, name)
        nums = ", ".join(f"{v:.1f}" for v in values)
        foods.append(f"    ('{fid}', '{name}', '{category}', {nums}, '{source}', '{ref}')")
        for i, (label, grams) in enumerate(pairs(portion_text)):
            portions.append(f"    ('{uuid.uuid5(NS, name + label)}', '{fid}', '{label}', {grams:g}, {i})")

    for category, (name, fdc, portion_text) in direct:
        fid = fdc.lstrip("~")
        add(name, category, usda[fid], "usda_similar" if fdc.startswith("~") else "usda", f"FDC {fid}", portion_text)
    for category, (name, cooked, items, portion_text) in recipes:
        parts = pairs(items)
        values = [sum(usda[INGREDIENTS[k]][n] * g for k, g in parts) / float(cooked) for n in range(4)]
        add(name, category, values, "recipe", "scripts/foods/recipes.txt", portion_text)

    print("INSERT INTO foods (id, name, category, kcal, protein_g, carb_g, fat_g, source, source_ref) VALUES")
    print(",\n".join(foods) + ";\n")
    print("INSERT INTO food_portions (id, food_id, label, grams, position) VALUES")
    print(",\n".join(portions) + ";")
    print(f"{len(direct)} USDA, {len(recipes)} tarif", file=sys.stderr)


if __name__ == "__main__":
    main()
