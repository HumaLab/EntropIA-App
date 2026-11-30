import importlib.util, json, collections
spec = importlib.util.spec_from_file_location("score", "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench/score.py")
sc = importlib.util.module_from_spec(spec); spec.loader.exec_module(sc)
R="/tmp/entropia-ml/user_gt"
rows=[json.loads(l) for l in open("out/all.jsonl")]
cells=json.load(open("out/cells_all.json"))
# rule check
fails=[]
for G in ("112","1917","1915","all169"):
    for lv in range(1,6):
        for t in ("spread","single","cover","stack","other","receipt"):
            a=cells.get(f"v3_ship|{G}|{lv}|{t}"); b=cells.get(f"legacy|{G}|{lv}|{t}")
            if not a: continue
            if a["h3"]>b["h3"] or a["h1"]>b["h1"]: fails.append((G,lv,t,a["h3"],b["h3"],a["h1"],b["h1"]))
print("RULE violations (G,lv,type,h3v3,h3leg,h1v3,h1leg):",fails)
# per level totals
for cfg in ("legacy","v3_ship"):
    for lv in range(1,6):
        tot=collections.Counter()
        for G in ("112","1917","1915"):
            for k,v in cells.items():
                c,g,l,t=k.split("|")
                if c==cfg and g==G and int(l)==lv:
                    for f in ("n","app","ok","h1","h3"): tot[f]+=v[f]
        print(cfg,"L%d"%lv,dict(tot))
# losses
gt={}
def loss(r):
    s,i=r["gid"].split(":",1); g=json.load(open(f"{R}/{s}/images/{i}.json"))
    return sc.poly_metrics(g["corners"],r["quad"],g["page_w"],g["page_h"])
print("\n-- v3_ship photos with loss>1% (all levels) --")
for r in rows:
    if r["cfg"]=="v3_ship" and r["quad"]:
        m=loss(r)
        if m["content_loss"]>0.01: print(f"L{r['level']} {r['type']:6s} {r['gid'][-28:]:28s} loss={m['content_loss']:.4f} iou={m['iou']:.3f} src={r['src']} outset={r['outset']} mconf={r['mconf']:.3f}")
print("\n-- max loss v3_ship per level --")
mx=collections.defaultdict(float)
for r in rows:
    if r["cfg"]=="v3_ship" and r["quad"]:
        mx[r["level"]]=max(mx[r["level"]],loss(r)["content_loss"])
print(dict(mx))
print("\n-- src distribution v3_ship L5 --", collections.Counter(r["src"] for r in rows if r["cfg"]=="v3_ship" and r["level"]==5 and r["quad"]))
print("-- legacy photos loss>3% --")
for r in rows:
    if r["cfg"]=="legacy" and r["quad"]:
        m=loss(r)
        if m["content_loss"]>0.03: print(f"L{r['level']} {r['type']:6s} {r['gid'][-28:]:28s} loss={m['content_loss']:.4f}")
