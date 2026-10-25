"""Paired Wilcoxon signed-rank test (normal approximation with tie and continuity correction), zero differences
dropped (Wilcoxon's method), matched-pairs rank-biserial effect size, Holm correction."""
import math

def wilcoxon(x, y):
    d = [a - b for a, b in zip(x, y) if abs(a - b) > 1e-12]
    n = len(d)
    if n == 0:
        return {"n": 0, "p": 1.0, "r": 0.0}
    order = sorted(range(n), key=lambda i: abs(d[i]))
    ranks = [0.0] * n
    ties = []
    i = 0
    while i < n:
        j = i
        while j + 1 < n and abs(abs(d[order[j + 1]]) - abs(d[order[i]])) < 1e-12:
            j += 1
        avg = (i + j) / 2 + 1
        for k in range(i, j + 1):
            ranks[order[k]] = avg
        ties.append(j - i + 1)
        i = j + 1
    w_plus = sum(r for r, v in zip(ranks, d) if v > 0)
    w_minus = sum(r for r, v in zip(ranks, d) if v < 0)
    mean = n * (n + 1) / 4
    var = n * (n + 1) * (2 * n + 1) / 24 - sum(t ** 3 - t for t in ties) / 48
    w = min(w_plus, w_minus)
    z = (w - mean + 0.5) / math.sqrt(var) if var > 0 else 0.0
    p = min(1.0, 2 * 0.5 * math.erfc(-z / math.sqrt(2)))
    r = (w_plus - w_minus) / (w_plus + w_minus)
    return {"n": n, "p": p, "r": r, "w_plus": w_plus, "w_minus": w_minus}

def holm(pvalues):
    m = len(pvalues)
    order = sorted(range(m), key=lambda i: pvalues[i])
    adjusted = [0.0] * m
    running = 0.0
    for rank, i in enumerate(order):
        running = max(running, min(1.0, (m - rank) * pvalues[i]))
        adjusted[i] = running
    return adjusted

if __name__ == "__main__":
    # Textbook check: differences from SciPy's documentation; exact two-sided p = 0.0413,
    # normal approximation with continuity correction ~0.044
    d = [6, 8, 14, 16, 23, 24, 28, 29, 41, -48, 49, 56, 60, -67, 75]
    res = wilcoxon(d, [0] * len(d))
    print("exemplo de referencia: W- =", res["w_minus"], "p =", round(res["p"], 4), "(esperado W-=24, p~0.044)")
    print("dados iguais:", wilcoxon([1, 2, 3], [1, 2, 3]))
