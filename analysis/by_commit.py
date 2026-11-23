"""Sensitivity analysis: repeat the paired tests with one observation per commit instead of one per query.

Several queries come from the same commit (several seed files per commit in the file-level evaluation, several
changed methods per commit in ALEXANDRIA), so query-level observations are not independent. Here each approach's
metric is first averaged over the queries of a commit, and the Wilcoxon test (Holm correction) is run on the commit
means. If the conclusions match the query-level tests, the dependence does not change them.

The agent experiment already has one query per commit and is not repeated here.

Inputs (relative to the project folder given as the first argument):
  - output/alexandria-<repo>.csv (changeimpact.AlexandriaEvaluation) and output/athena/<model>/athena_<scope>.csv;
  - optionally, the file-level CSVs of changeimpact.Evaluation, one per project, as further arguments.

Usage: python analysis/by_commit.py <change-impact folder> [file-level-csv ...]
Without file-level CSVs, every CSV in output/ except alexandria-*.csv is read. The project comes from the file name
(evaluation.csv is the pilot, commons-csv; evaluation-lang.csv, bidir-lang.csv, ... are commons-lang).
"""
import csv, os, sys
from collections import defaultdict
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from wilcoxon import wilcoxon, holm

base = sys.argv[1]
REPOS = {"compress": "apache/commons-compress", "lang": "apache/commons-lang"}


def mean(values):
    return sum(values) / len(values)


def by_commit(pairs):
    """{query key: (a, b)} with key = parent|... -> two lists of commit means, in the same commit order."""
    groups = defaultdict(list)
    for key, ab in pairs.items():
        groups[key.split("|", 1)[0]].append(ab)
    commits = sorted(groups)
    return [mean([a for a, _ in groups[c]]) for c in commits], [mean([b for _, b in groups[c]]) for c in commits]


def report(title, tests):
    """tests: list of (label, metric, a, b), where a is this project's approach."""
    if not tests:
        return
    results = [wilcoxon(a, b) for _, _, a, b in tests]
    adj = holm([r["p"] for r in results])
    print(f"\n{title}")
    print(f"{'comparison':44} {'metric':7} {'n':>4} {'n!=0':>5} {'mean A':>8} {'mean B':>8} {'r':>6} {'p':>9} {'p Holm':>9}  conclusion")
    for (label, m, a, b), r, pa in zip(tests, results, adj):
        concl = ("A BETTER" if r["r"] > 0 else "A WORSE") if pa < 0.05 else "no significant difference"
        print(f"{label:44} {m:7} {len(a):>4} {r['n']:>5} {mean(a):8.3f} {mean(b):8.3f} {r['r']:6.2f} {r['p']:9.2g} {pa:9.2g}  {concl}")


# --- ALEXANDRIA: the same 24 tests as analysis/compare.py, on commit (parent) means -------------------------------

def ours(repo):
    out, seen = defaultdict(dict), defaultdict(int)
    for r in csv.DictReader(open(f"{base}/output/alexandria-{repo}.csv", encoding="utf-8")):
        k = (r["scope"], r["approach"], r["parent"], r["method_path"])
        occ = seen[k]; seen[k] += 1
        out[(r["scope"], r["approach"])][f"{r['parent']}|{r['method_path']}|{occ}"] = (float(r["rr"]), float(r["ap"]))
    return out


def athena(model, scope, repo_name):
    out, seen = {}, defaultdict(int)
    for r in csv.DictReader(open(f"{base}/output/athena/{model}/athena_{scope}.csv", encoding="utf-8")):
        if r["repo"] != repo_name:
            continue
        k = f"{r['parent commit']}|{r['method path']}"
        occ = seen[k]; seen[k] += 1
        out[f"{k}|{occ}"] = (float(r["RR"]), float(r["AP"]))
    return out


tests = []
for short, name in REPOS.items():
    o = ours(short)
    tiered = o[("whole", "tiered")]
    others = [(f"{short} whole: tiered vs {x}", o[("whole", x)]) for x in ["graph", "co-change"]]
    for scope, model, label in [("whole", "GraphCodeBERT", "ATHENA"), ("whole", "TFIDF", "TF-IDF"),
                                ("outer", "UniXcoder", "ATHENA"), ("outer", "TFIDF", "TF-IDF")]:
        others.append((f"{short} {scope}: tiered vs {label}", athena(model, scope, name), o[(scope, "tiered")]))
    for item in others:
        label, other = item[0], item[1]
        mine = item[2] if len(item) > 2 else tiered
        keys = [k for k in mine if k in other]
        for m, idx in [("RR", 0), ("AP", 1)]:
            a, b = by_commit({k: (mine[k][idx], other[k][idx]) for k in keys})
            tests.append((label, m, a, b))
report("ALEXANDRIA, one observation per parent commit (Holm correction across all tests below)", tests)


# --- File level: the comparisons the text relies on, on commit means ----------------------------------------------

FILE_TESTS = [  # (category, metric, approach A, approach B)
    ("test", "f1", "intersection", "graph"),
    ("test", "f1", "intersection", "co-change"),
    ("application", "f1", "co-change", "graph"),
    ("application", "f1", "bidir-1", "graph"),
    ("application", "r_at_10", "tiered-bidir", "tiered"),
]

def project(path):
    """evaluation.csv -> csv (the pilot); evaluation-lang.csv, bidir-lang.csv, tiered-bidir-lang.csv -> lang."""
    stem = os.path.basename(path)[:-4]
    return stem.rsplit("-", 1)[1] if "-" in stem else "csv"


paths = sys.argv[2:]
if not paths:  # default: every file-level CSV in output/ (the approaches were run in separate files per project)
    folder = os.path.join(base, "output")
    paths = [os.path.join(folder, f) for f in sorted(os.listdir(folder))
             if f.endswith(".csv") and not f.startswith("alexandria")]
rows = defaultdict(dict)  # (project, category, approach) -> {commit|seed: row}
for path in paths:
    if not os.path.exists(path):
        found = sorted(f for f in os.listdir(os.path.join(base, "output")) if f.endswith(".csv"))
        sys.exit(f"file not found: {path}\nCSVs in output/: {', '.join(found)}")
    for r in csv.DictReader(open(path, encoding="utf-8")):
        rows[(project(path), r["category"], r["approach"])][f"{r['commit']}|{r['seed']}"] = r

tests = []
for proj in ["csv", "compress", "lang"]:
    for category, metric, a_name, b_name in FILE_TESTS:
        a_rows, b_rows = rows.get((proj, category, a_name), {}), rows.get((proj, category, b_name), {})
        keys = [k for k in a_rows if k in b_rows]
        if not keys:
            print(f"warning: {proj} has no data for {category} {a_name} vs {b_name}")
            continue
        a, b = by_commit({k: (float(a_rows[k][metric]), float(b_rows[k][metric])) for k in keys})
        tests.append((f"{proj} {category}: {a_name} vs {b_name}", metric, a, b))
report("File-level, one observation per commit (Holm correction across all tests below)", tests)
print("\nr = rank-biserial correlation (+1: A always better); two-sided test; alpha 0.05 after Holm.")