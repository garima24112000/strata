"""Lines up the paced client's slow PINGs with the GC pauses and safepoints of every JVM of a run.

    python3 -I scripts/bench/slow-pings.py build/bench-fairness/<run folder>

For a folder written by scripts/bench-fairness.sh --gc-log --slow-ms N: for each run directory,
every slow PING (send time on the wall clock, latency) and every pause or safepoint, in any of the
run's JVMs (gc-server.log, gc-flood<i>.log, gc-paced.log), whose interval overlaps it. A pause's
interval ends at its log line's time and lasts its logged duration. The log times have a resolution
of 1 ms. Prints one line per slow PING, then per run the longest pause and safepoint of each JVM.
"""
import datetime
import glob
import os
import re
import sys

LINE = re.compile(r"^\[(?P<t>[^\]]+)\]\[[^\]]+\]\[(?P<level>[^\]]+)\]\[(?P<tags>[^\]]+)\]\s*(?P<msg>.*)$")
PAUSE_MS = re.compile(r"Pause .* (?P<ms>[0-9.]+)ms$")
SAFEPOINT = re.compile(r'Safepoint "(?P<op>[^"]+)".*Total: (?P<ns>[0-9]+) ns')


def epoch_ms(stamp):
    # 2026-12-19T01:18:44.684-0500
    return datetime.datetime.strptime(stamp, "%Y-%m-%dT%H:%M:%S.%f%z").timestamp() * 1000.0


def events(path):
    out = []
    with open(path, errors="replace") as f:
        for line in f:
            m = LINE.match(line.strip())
            if not m:
                continue
            end = epoch_ms(m.group("t"))
            msg = m.group("msg")
            p = PAUSE_MS.search(msg)
            if p and "safepoint" not in m.group("tags"):
                d = float(p.group("ms"))
                out.append(("gc", end - d, end, d, msg[:90]))
                continue
            s = SAFEPOINT.search(msg)
            if s:
                d = int(s.group("ns")) / 1e6
                out.append(("safepoint", end - d, end, d, s.group("op")))
    return out


def main(folder):
    runs = sorted(d for d in glob.glob(os.path.join(folder, "r*-b*-f*")) if os.path.isdir(d))
    for run in runs:
        name = os.path.basename(run)
        slow = []
        paced = os.path.join(run, "paced.out")
        if os.path.exists(paced):
            for line in open(paced):
                if line.startswith("slow "):
                    _, sent, lat = line.split()
                    slow.append((float(sent), float(lat)))
        logs = {os.path.basename(p)[3:-4]: events(p) for p in sorted(glob.glob(os.path.join(run, "gc-*.log")))}
        print(f"== {name}: {len(slow)} slow PINGs; JVM logs: {', '.join(logs) or 'none'}")
        for sent, lat in slow:
            lo, hi = sent, sent + lat
            hits = []
            for jvm, evs in logs.items():
                for kind, a, b, d, what in evs:
                    if b >= lo - 1 and a <= hi + 1 and d >= 0.5:
                        hits.append(f"{jvm} {kind} {d:.1f} ms ({what})")
            when = datetime.datetime.fromtimestamp(sent / 1000).strftime("%H:%M:%S.%f")[:-3]
            print(f"  slow PING sent {when}, {lat:.1f} ms: " + ("; ".join(hits) if hits else "no pause or safepoint of 0.5 ms or more in any JVM"))
        for jvm, evs in logs.items():
            g = [e for e in evs if e[0] == "gc"]
            sp = [e for e in evs if e[0] == "safepoint"]
            gmax = max((e[3] for e in g), default=0.0)
            spmax = max((e[3] for e in sp), default=0.0)
            over = sum(1 for e in evs if e[3] >= 20)
            print(f"  {jvm}: {len(g)} GC pauses, longest {gmax:.1f} ms; {len(sp)} safepoints, longest {spmax:.1f} ms; "
                  f"{over} of 20 ms or more")


if __name__ == "__main__":
    main(sys.argv[1])
