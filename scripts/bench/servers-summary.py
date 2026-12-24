"""Summary of one scripts/bench-servers.sh run: python3 -I servers-summary.py RUN_DIR > summary.md

Medians and ranges over the clean rounds (status "ok"); a case that failed a check is listed and
left out. The comparison of threads and event-loop applies ADR-001's thresholds for a real
difference: the ranges do not overlap, and the medians differ by at least 10% (throughput), 25%
(p99) or 20% (memory). The comparison only reports; the decision is made in ADR-001.
"""
import csv
import os
import statistics
import sys

THRESHOLD = {"rps": 0.10, "p99_ms": 0.25, "p50_ms": 0.25, "mem": 0.20}
MIN_CLEAN = 4


def rows(path):
    if not os.path.exists(path):
        return []
    with open(path, newline="") as f:
        return [r for r in csv.DictReader(f, delimiter="\t")]


def num(v):
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def stat(values):
    values = [v for v in values if v is not None]
    if not values:
        return None
    return statistics.median(values), min(values), max(values), len(values)


def fmt(s, unit="", scale=1.0, digits=2):
    if s is None:
        return "n/a"
    med, lo, hi, n = s
    f = "{:.%df}" % digits
    return f"{f.format(med / scale)}{unit} ({f.format(lo / scale)}–{f.format(hi / scale)}) n={n}"


def compare(a, b, key):
    """'real' / 'no difference shown' / 'not measured' for servers a and b (stats tuples)."""
    if a is None or b is None or a[3] < MIN_CLEAN or b[3] < MIN_CLEAN:
        return "not measured", None
    diff = (b[0] - a[0]) / a[0] if a[0] else 0.0
    overlap = not (a[2] < b[1] or b[2] < a[1])
    real = (not overlap) and abs(diff) >= THRESHOLD[key]
    return ("real" if real else "no difference shown"), diff


def main(out):
    raw = rows(os.path.join(out, "raw.tsv"))
    mem = rows(os.path.join(out, "memory.tsv"))
    gc = rows(os.path.join(out, "gc.tsv"))
    runs = rows(os.path.join(out, "runs.tsv"))
    servers = []
    for r in raw:
        if r["server"] not in servers:
            servers.append(r["server"])
    cases = []
    for r in raw:
        k = (r["case"], r["test"])
        if k not in cases and r["test"] in ("SET", "GET"):
            cases.append(k)

    print("# bench-servers summary\n")
    with open(os.path.join(out, "session.txt")) as f:
        print("```")
        print(f.read().rstrip())
        print("```\n")
    print("Median (min–max) over the clean rounds; n = clean rounds. redis-benchmark sends a client's next")
    print("request only after the reply, so p99 and max understate waiting time (coordinated omission).")
    print("redis-server is a reference, not a target, and saves nothing; session.txt has Strata's --durability.\n")

    def cell(server, case, test, key):
        ok = [num(r[key]) for r in raw if r["server"] == server and r["case"] == case and r["test"] == test
              and r["status"] == "ok"]
        return stat(ok)

    for key, title, unit, scale, digits in (
            ("rps", "Throughput (thousand requests/s)", "k", 1000.0, 1),
            ("p50_ms", "p50 (ms)", "", 1.0, 3),
            ("p99_ms", "p99 (ms; understated, see above)", "", 1.0, 3),
            ("max_ms", "max (ms)", "", 1.0, 3)):
        print(f"## {title}\n")
        print("| Case | Test | " + " | ".join(servers) + " |")
        print("|---|---|" + "---|" * len(servers))
        for case, test in cases:
            print(f"| {case} | {test} | " + " | ".join(fmt(cell(s, case, test, key), unit, scale, digits)
                                                     for s in servers) + " |")
        print()

    if "threads" in servers and "event-loop" in servers:
        print("## threads against event-loop (ADR-001's thresholds)\n")
        print("| Case | Test | Throughput: event-loop vs threads | p99: event-loop vs threads | Client-limited (all within 10%) |")
        print("|---|---|---|---|---|")
        for case, test in cases:
            out_cells = []
            for key in ("rps", "p99_ms"):
                verdict, diff = compare(cell("threads", case, test, key), cell("event-loop", case, test, key), key)
                out_cells.append(verdict if diff is None else f"{diff * 100:+.1f}%: {verdict}")
            meds = [cell(s, case, test, "rps") for s in servers]
            if all(m is not None for m in meds) and len(meds) == 3:
                lo, hi = min(m[0] for m in meds), max(m[0] for m in meds)
                limited = "yes" if hi <= lo * 1.10 else "no"
            else:
                limited = "n/a"
            print(f"| {case} | {test} | {out_cells[0]} | {out_cells[1]} | {limited} |")
        print()

    print("## Memory (MiB)\n")
    points = []
    for r in mem:
        if r["point"] not in points:
            points.append(r["point"])
    fields = (("rss_kb", "RSS"), ("rss_after_gc_kb", "RSS after full GC"),
              ("heap_used_after_gc_kb", "heap used after full GC (redis: used_memory)"),
              ("heap_committed_kb", "heap committed"), ("nmt_committed_kb", "NMT committed"),
              ("thread_stacks_committed_kb", "platform thread stacks (NMT)"), ("threads", "platform threads"))
    print("| Server | Point | " + " | ".join(t for _, t in fields) + " |")
    print("|---|---|" + "---|" * len(fields))
    for s in servers:
        for p in points:
            sel = [r for r in mem if r["server"] == s and r["point"] == p and not (r.get("rss_kb") or "").startswith("BLOCKED")]
            if not sel:
                continue
            cells = []
            for k, _ in fields:
                st = stat([num(r.get(k)) for r in sel])
                cells.append(fmt(st, "", 1.0, 0) if k == "threads" else fmt(st, "", 1024.0, 1))
            print(f"| {s} | {p} | " + " | ".join(cells) + " |")
    blocked = [r for r in mem if (r.get("rss_kb") or "").startswith("BLOCKED")]
    for r in blocked:
        print(f"\nBlocked: round {r['round']} {r['server']} {r['point']}: {r['rss_kb']}")
    print()
    if "threads" in servers and "event-loop" in servers:
        idle = [p for p in points if p.startswith("idle")]
        for p in idle:
            def heap_plus_stacks(s):
                v = []
                for r in mem:
                    if r["server"] == s and r["point"] == p:
                        h, st = num(r.get("heap_used_after_gc_kb")), num(r.get("thread_stacks_committed_kb"))
                        if h is not None and st is not None:
                            v.append(h + st)
                return stat(v)
            a, b = heap_plus_stacks("threads"), heap_plus_stacks("event-loop")
            verdict, diff = compare(a, b, "mem")
            print(f"Heap after full GC plus platform thread stacks at {p}: threads {fmt(a, '', 1024.0, 1)} MiB, "
                  f"event-loop {fmt(b, '', 1024.0, 1)} MiB; event-loop vs threads "
                  f"{'n/a' if diff is None else f'{diff * 100:+.1f}%'}: {verdict}\n")

    if gc:
        print("## GC pauses per server process (not counting the full GCs the memory steps ask for)\n")
        print("| Server | Pauses | Longest (ms) | Total (ms) | Other full GCs |")
        print("|---|---|---|---|---|")
        for s in servers:
            sel = [r for r in gc if r["server"] == s]
            if not sel:
                continue
            print(f"| {s} | {fmt(stat([num(r['pauses']) for r in sel]), '', 1.0, 0)} | "
                  f"{fmt(stat([num(r['longest_ms']) for r in sel]), '', 1.0, 1)} | "
                  f"{fmt(stat([num(r['total_ms']) for r in sel]), '', 1.0, 1)} | "
                  f"{sum(int(r['full_gcs']) for r in sel)} |")
        print()

    bad = [r for r in raw if r["status"] != "ok"]
    print("## Rounds left out of the medians\n")
    if not bad:
        print("None: every case of every round passed its checks.\n")
    for r in bad:
        print(f"- round {r['round']} {r['server']} {r['case']} {r['test']}: {r['status']}: {r['note']}")
    print()
    print("## Runs and the machine\n")
    print("| Round | Server | Busiest other before | During the load (500-client case) | Flag | Load (1 min) | Swap used | Idle connections reached |")
    print("|---|---|---|---|---|---|---|---|")
    for r in runs:
        print(f"| {r['round']} | {r['server']} | {r['other_before']} | {r['other_during']} | {r['flag']} | "
              f"{r['load_1min']} | {r['swap']} | {r['idle_reached']} |")


if __name__ == "__main__":
    main(sys.argv[1])
