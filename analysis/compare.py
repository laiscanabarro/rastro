"""Paired significance tests for the ALEXANDRIA evaluation: this project approaches against each other and against ATHENA
and TF-IDF, query by query (Wilcoxon signed-rank, Holm correction over all tests).

Inputs (relative to the project folder given as the only argument): output/alexandria-<repo>.csv, written by
changeimpact.AlexandriaEvaluation, and output/athena/<model>/athena_<scope>.csv, ATHENA's published per-query results.

Usage: python analysis/compare.py <change-impact folder>
"""
import csv, sys, os
from collections import defaultdict, deque
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from wilcoxon import wilcoxon, holm

base = sys.argv[1]
REPOS = {"compress": "apache/commons-compress", "lang": "apache/commons-lang"}

def ours(repo):
    """(scope, approach) -> list of (key, rr, ap) in file order; key = parent|path|occurrence."""
    out = defaultdict(list)
    seen = defaultdict(int)
    for r in csv.DictReader(open(f"{base}/output/alexandria-{repo}.csv", encoding="utf-8")):
        k = (r["scope"], r["approach"], r["parent"], r["method_path"])
        occ = seen[k]; seen[k] += 1
        out[(r["scope"], r["approach"])].append((f"{r['parent']}|{r['method_path']}|{occ}", float(r["rr"]), float(r["ap"])))
    return out

def athena(model, scope, repo_name):
    path = f"{base}/output/athena/{model}/athena_{scope}.csv"
    out, seen = {}, defaultdict(int)
    for r in csv.DictReader(open(path, encoding="utf-8")):
        if r["repo"] != repo_name: continue
        k = f"{r['parent commit']}|{r['method path']}"
        occ = seen[k]; seen[k] += 1
        out[f"{k}|{occ}"] = (float(r["RR"]), float(r["AP"]))
    return out

tests = []  # (label, metric, ours_values, other_values)
for short, name in REPOS.items():
    o = ours(short)
    tiered_whole = {k: (rr, ap) for k, rr, ap in o[("whole", "tiered")]}
    for other in ["graph", "co-change"]:
        oth = {k: (rr, ap) for k, rr, ap in o[("whole", other)]}
        keys = [k for k in tiered_whole if k in oth]
        for m, idx in [("RR", 0), ("AP", 1)]:
            tests.append((f"{short} whole: faixas vs {other}", m, [tiered_whole[k][idx] for k in keys], [oth[k][idx] for k in keys]))
    for scope, model, label in [("whole", "GraphCodeBERT", "ATHENA"), ("whole", "TFIDF", "TF-IDF"),
                                ("outer", "UniXcoder", "ATHENA"), ("outer", "TFIDF", "TF-IDF")]:
        ath = athena(model, scope, name)
        mine = {k: (rr, ap) for k, rr, ap in o[(scope, "tiered")]}
        keys = [k for k in mine if k in ath]
        for m, idx in [("RR", 0), ("AP", 1)]:
            tests.append((f"{short} {scope}: faixas vs {label}", m, [mine[k][idx] for k in keys], [ath[k][idx] for k in keys]))

results = [wilcoxon(a, b) for _, _, a, b in tests]
adj = holm([r["p"] for r in results])
print(f"{'comparacao':40} {'met':3} {'n':>4} {'media nossa':>11} {'media outra':>11} {'r':>6} {'p':>9} {'p Holm':>9}  conclusao")
for (label, m, a, b), r, pa in zip(tests, results, adj):
    ma, mb = sum(a) / len(a), sum(b) / len(b)
    concl = ("nossa MELHOR" if r["r"] > 0 else "nossa PIOR") if pa < 0.05 else "sem diferenca significativa"
    print(f"{label:40} {m:3} {len(a):>4} {ma:11.3f} {mb:11.3f} {r['r']:6.2f} {r['p']:9.2g} {pa:9.2g}  {concl}")
print("r = correlacao rank-biserial (+1: nossa sempre melhor, -1: sempre pior); teste bilateral; alfa 0,05 apos Holm.")
