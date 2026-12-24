"""Summary of one scripts/bench-log.sh run: python3 -I log-summary.py RUN_DIR > summary.md

Medians and ranges over the rounds that are neither BUSY nor ERROR; how many there were is always shown.
"""
import csv
import os
import re
import statistics
import sys
from collections import defaultdict


def rows(path):
    with open(path, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def cell(values, digits=0):
    if not values:
        return "no clean round"
    f = f"{{:,.{digits}f}}"
    return f"{f.format(statistics.median(values))} ({f.format(min(values))}–{f.format(max(values))})"


def sets(raw, runs):
    clients = sorted({int(r["clients"]) for r in raw})
    groups = defaultdict(list)
    for r in raw:
        if r["flag"] == "-":
            groups[r["server"], int(r["clients"])].append(r)
    servers = list(dict.fromkeys(r["server"] for r in raw))
    for title, key, digits in (("SET per second", "rps", 0), ("p99, ms", "p99_ms", 2), ("p50, ms", "p50_ms", 2)):
        print(f"\n**{title}: median (range)**\n")
        print("| Server | " + " | ".join(f"{c} clients" for c in clients) + " |")
        print("|---" * (len(clients) + 1) + "|")
        for s in servers:
            print(f"| {s} | " + " | ".join(cell([float(r[key]) for r in groups[s, c]], digits) for c in clients) + " |")
    print("\nClean rounds: " + ", ".join(f"{s} {'/'.join(str(len(groups[s, c])) for c in clients)}" for s in servers))
    for r in raw:
        if r["flag"] != "-":
            print(f"- left out: round {r['round']}, {r['server']}, {r['clients']} clients: {r['flag']}, "
                  f"before {r['busiest_before']}, during {r['busiest_during']}")
    unsynced = defaultdict(list)
    for r in runs:
        if r["max_unsynced_bytes"] not in ("-", "0"):
            unsynced[r["server"]].append(int(r["max_unsynced_bytes"]))
    for s, v in unsynced.items():
        print(f"- most unsynced acknowledged bytes, {s}: {max(v):,}")


def recovery(raw):
    print("\n| Values | Log in the file cache | Clean rounds | Recovery, ms | Process start to first PONG, ms |\n|---|---|---|---|---|")
    groups = defaultdict(list)
    for r in raw:
        groups[r["value_bytes"], r["cache"]].append(r)
    for (size, cache), rs in groups.items():
        clean = [r for r in rs if r["flag"] == "-"]
        found = [re.search(r"in ([0-9,]+) ms", r["recovery_line"]) for r in clean]
        took = [float(m.group(1).replace(",", "")) for m in found if m]
        share = ", ".join(sorted({r["resident_before"] + "%" for r in rs}))
        print(f"| {size} bytes | {cache} ({share} in memory) | {len(clean)} of {len(rs)} | {cell(took)} | "
              + cell([float(r["until_pong_ms"]) for r in clean]) + " |")


def main(out):
    raw = rows(os.path.join(out, "raw.tsv"))
    if "server" in raw[0]:
        sets(raw, rows(os.path.join(out, "runs.tsv")))
    else:
        recovery(raw)


main(sys.argv[1])
