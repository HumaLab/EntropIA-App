import importlib.util, json, sys, collections
spec = importlib.util.spec_from_file_location("score", "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench/score.py")
sc = importlib.util.module_from_spec(spec); spec.loader.exec_module(sc)
ROOT = "/tmp/entropia-ml/user_gt"
rows = [json.loads(l) for l in open(sys.argv[1])]
gt = {}
def getgt(r):
    s, i = r["gid"].split(":", 1)
    if r["gid"] not in gt:
        g = json.load(open(f"{ROOT}/{s}/images/{i}.json"))
        gt[r["gid"]] = (g["corners"], g["page_w"], g["page_h"])
    return gt[r["gid"]]
cells = collections.defaultdict(lambda: dict(n=0, app=0, ok=0, h1=0, h3=0, bad=[], srcs=collections.Counter()))
photos = collections.defaultdict(set)
for r in rows:
    g, w, h = getgt(r)
    grp = {"agn1917_eval":"1917","agn1915_eval":"1915"}.get(r["set"],"112")
    for G in (grp, "all169"):
        c = cells[(r["cfg"], G, r["level"], r["type"])]
        photos[(r["cfg"], G, r["level"], r["type"])].add(r["gid"])
        c["n"] += 1
        if r["quad"] is None: continue
        m = sc.poly_metrics(g, r["quad"], w, h)
        c["app"] += 1; c["srcs"][r["src"]] += 1
        if m["iou"] >= 0.90: c["ok"] += 1
        if m["content_loss"] > 0.01: c["h1"] += 1
        if m["content_loss"] > 0.03: c["h3"] += 1
        if m["content_loss"] > 0.03 or m["content_loss"] > 0.01 and G == "all169":
            c["bad"].append((r["gid"], round(m["content_loss"], 4), round(m["iou"], 3), r["src"]))
json.dump({"|".join(map(str, k)): {**v, "srcs": dict(v["srcs"])} for k, v in cells.items()}, open(sys.argv[2], "w"))
types = ["spread", "single", "cover", "stack", "other", "receipt"]
def cell(c): return f"a{c['app']} ok{c['ok']} h3={c['h3']} h1={c['h1']}" if c else "-"
for G in ("112", "1917", "1915", "all169"):
    print(f"\n=== {G} ===")
    for lv in range(1, 6):
        for cfg in ("legacy", "v3_ship", "v3_oldtable"):
            line = f"L{lv} {cfg:12s}"
            for t in types:
                c = cells.get((cfg, G, lv, t))
                if c: line += f" | {t}[n{c['n']}] {cell(c)}"
            print(line)
