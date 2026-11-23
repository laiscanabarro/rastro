"""Paired tests for the coding-agent experiment on ALEXANDRIA (Wilcoxon signed-rank, Holm correction), on the 93
queries of the experiment.

Each agent condition is the mean over its repetitions per query (as in AgentMetrics' summary). Comparisons:
  1. main family (Holm over all of it): agent + context vs pure agent, and each agent condition vs the tool alone
     ("tiered" of AlexandriaEvaluation), ATHENA and TF-IDF, in RR and AP, in the whole and outer scopes (the scopes
     tested in Table 5.2; ATHENA = GraphCodeBERT for whole, UniXcoder for outer, as there);
  2. secondary family (Holm separately): effort (tool calls, seconds, tokens), stability (standard deviation of RR over
     the repetitions) and the Claude Code version check (repetition 1 on the old version vs repetitions 2-3 on the new).

Inputs (relative to the project folder given as the only argument): output/agent/metrics.csv (AgentMetrics),
output/agent/runs/*/*/*/meta.json (run_agent.py), output/alexandria-<repo>.csv (AlexandriaEvaluation) and
output/athena/<model>/athena_<scope>.csv (ATHENA's published results).

Usage: python analysis/agent_compare.py <change-impact folder>
"""
import csv, glob, json, os, statistics, sys
from collections import defaultdict
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from wilcoxon import wilcoxon, holm

base = sys.argv[1]
REPOS = {"apache/commons-compress": "compress", "apache/commons-lang": "lang"}
SCOPES = ["whole", "outer"]
ATHENA_MODEL = {"whole": "GraphCodeBERT", "outer": "UniXcoder"}

# Agent: (condition, scope, query) -> list of (rep, rr, ap); query = parent|method_path
agent = defaultdict(list)
repo_of = {}
for r in csv.DictReader(open(f"{base}/output/agent/metrics.csv", encoding="utf-8")):
    q = f"{r['parent']}|{r['method_path']}"
    repo_of[q] = r["repo"]
    agent[(r["condition"], r["scope"], q)].append((int(r["rep"]), float(r["rr"]), float(r["ap"])))
queries = sorted(repo_of)


def agent_mean(condition, scope):
    return {q: (statistics.mean(v[1] for v in agent[(condition, scope, q)]),
                statistics.mean(v[2] for v in agent[(condition, scope, q)])) for q in queries}


def first_occurrence(rows, key, value):
    """query -> (rr, ap) from the first row of each query (a method path can repeat in a commit; same result)."""
    out = {}
    for r in rows:
        out.setdefault(key(r), value(r))
    return out


def tool(scope):
    rows = []
    for short in REPOS.values():
        rows += [r for r in csv.DictReader(open(f"{base}/output/alexandria-{short}.csv", encoding="utf-8"))
                 if r["scope"] == scope and r["approach"] == "tiered"]
    return first_occurrence(rows, lambda r: f"{r['parent']}|{r['method_path']}", lambda r: (float(r["rr"]), float(r["ap"])))


def athena(model, scope):
    rows = [r for r in csv.DictReader(open(f"{base}/output/athena/{model}/athena_{scope}.csv", encoding="utf-8"))
            if r["repo"] in REPOS]
    return first_occurrence(rows, lambda r: f"{r['parent commit']}|{r['method path']}", lambda r: (float(r["RR"]), float(r["AP"])))


def paired(label, metric, a, b):
    """a, b: query -> (rr, ap); only queries present in both (ATHENA drops queries without a hit in outer)."""
    idx = 0 if metric == "RR" else 1
    keys = [q for q in queries if q in a and q in b]
    return (label, metric, [a[q][idx] for q in keys], [b[q][idx] for q in keys])


def report(title, tests, higher_is_better=True):
    results = [wilcoxon(a, b) for _, _, a, b in tests]
    adj = holm([r["p"] for r in results])
    print(f"\n{title}")
    print(f"{'comparacao':44} {'met':6} {'n':>4} {'media A':>9} {'media B':>9} {'r':>6} {'p':>9} {'p Holm':>9}  conclusao")
    for (label, m, a, b), r, pa in zip(tests, results, adj):
        better = r["r"] > 0 if higher_is_better else r["r"] < 0
        concl = ("A MELHOR" if better else "A PIOR") if pa < 0.05 else "sem diferenca significativa"
        print(f"{label:44} {m:6} {len(a):>4} {statistics.mean(a):9.3f} {statistics.mean(b):9.3f} {r['r']:6.2f} "
              f"{r['p']:9.2g} {pa:9.2g}  {concl}")


# 1. Main family
main = []
for scope in SCOPES:
    pure, ctx = agent_mean("pure", scope), agent_mean("context", scope)
    others = [("ferramenta (faixas)", tool(scope)), ("ATHENA", athena(ATHENA_MODEL[scope], scope)),
              ("TF-IDF", athena("TFIDF", scope))]
    for m in ("RR", "AP"):
        main.append(paired(f"{scope}: agente+contexto vs agente puro", m, ctx, pure))
    for name, other in others:
        for cond, values in (("agente+contexto", ctx), ("agente puro", pure)):
            for m in ("RR", "AP"):
                main.append(paired(f"{scope}: {cond} vs {name}", m, values, other))
report("1. Acerto (A = primeiro da comparacao; media das repeticoes por consulta)", main)

# 2. Secondary family: effort, stability, version
meta = defaultdict(list)  # (condition, query) -> list of meta dicts
for path in glob.glob(f"{base}/output/agent/runs/*/*/*/meta.json"):
    m = json.load(open(path, encoding="utf-8"))
    meta[(m["condition"], m["case_id"])].append(m)
case_of = {}
for r in csv.DictReader(open(f"{base}/output/agent/queries.csv", encoding="utf-8")):
    case_of[f"{r['parent']}|{r['method_path']}"] = r["case_id"]


def tokens(m):
    u = m.get("usage") or {}
    return sum(u.get(k, 0) or 0 for k in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens", "output_tokens"))


def effort(field):
    return {c: {q: (statistics.mean(field(m) for m in meta[(c, case_of[q])]), 0) for q in queries} for c in ("context", "pure")}


secondary = []
for label, field in (("chamadas de ferramenta", lambda m: m["tool_calls"]), ("segundos", lambda m: m["seconds"]),
                     ("tokens", tokens)):
    e = effort(field)
    secondary.append(paired(f"esforco, {label}: contexto vs puro", "RR", e["context"], e["pure"])[:1] + ("media",) +
                     paired(f"", "RR", e["context"], e["pure"])[2:])
for scope in SCOPES:
    sd = {c: {q: (statistics.pstdev(v[1] for v in agent[(c, scope, q)]), 0) for q in queries} for c in ("context", "pure")}
    secondary.append((f"variacao do RR ({scope}): contexto vs puro", "dp", *paired("", "RR", sd["context"], sd["pure"])[2:]))
# Version: queries whose repetition 1 ran on the old Claude Code, rep 1 vs mean of reps 2-3, per condition (whole)
for cond in ("pure", "context"):
    old = [q for q in queries if any(m["rep"] == 1 and "2.1.296" in m["claude_code"] for m in meta[(cond, case_of[q])])]
    rep1 = {q: (next(v[1] for v in agent[(cond, "whole", q)] if v[0] == 1), 0) for q in old}
    later = {q: (statistics.mean(v[1] for v in agent[(cond, "whole", q)] if v[0] > 1), 0) for q in old}
    secondary.append((f"versao ({cond}, whole): rep 1 antiga vs reps 2-3", "RR", *paired("", "RR", rep1, later)[2:]))
report("2. Esforco, variacao e versao (A = primeiro; para esforco e variacao, menor e melhor)", secondary,
       higher_is_better=False)
print("\nr = correlacao rank-biserial (+1: A sempre maior, -1: sempre menor); teste bilateral; alfa 0,05 apos Holm.")
print("Na familia 2, 'A MELHOR' significa A menor (menos esforco, menos variacao); na linha da versao, so importa haver"
      " ou nao diferenca.")
