"""Check the worker traces and report paired latency and GET cost, without dependencies."""
import csv
import math
import statistics
import sys
from pathlib import Path

base = Path(sys.argv[1] if len(sys.argv) > 1 else "build/reports/recovery")
plans = ["FIXED_30", "FIXED_10", "EARLY_THEN_30", "EXTRA_IN_SLOT", "GUARDED"]


def read(filename):
    with (base / filename).open(encoding="utf-8", newline="") as stream:
        rows = list(csv.DictReader(stream))
    assert {r["plan"] for r in rows} == set(plans)
    for r in rows:
        times = [int(t) for t in r["get_times_ms"].split("|") if t]
        assert len(times) == int(r["gets"])
        assert times == sorted(set(times))
        visible = int(r.get("visible_ms", r.get("upload_wait_observed_ms")))
        assert visible - int(r["ready_ms"]) == int(r["lag_ms"]) >= 0
        assert not times or times[-1] <= visible
    return rows


def report(label, rows, keys):
    def indexed(plan):
        subset = [r for r in rows if r["plan"] == plan]
        table = {tuple(r[k] for k in keys): r for r in subset}
        assert len(table) == len(subset) > 0
        return table

    ref = indexed(plans[0])
    print(f"\n{label} ({len(ref)} paired inputs per plan)")
    print("plan,gets,mean_lag_s,p95_lag_s,faster,same,slower,max_extra_gets")
    for plan in plans:
        table = indexed(plan)
        assert ref.keys() == table.keys()
        times = sorted(int(r["lag_ms"]) for r in table.values())
        delta = [int(table[k]["lag_ms"]) - int(ref[k]["lag_ms"]) for k in ref]
        extra = [int(table[k]["gets"]) - int(ref[k]["gets"]) for k in ref]
        print(plan, sum(int(r["gets"]) for r in table.values()), round(statistics.mean(times)/1000, 3),
              times[math.ceil(len(times)*0.95)-1]/1000, sum(x < 0 for x in delta),
              delta.count(0), sum(x > 0 for x in delta), max(extra), sep=",")
        if plan == "GUARDED":
            assert max(delta) <= 0 and max(extra) <= 1, label


matrix = read("matrix.csv")
burst = read("burst.csv")
assert len(matrix) == 588 * len(plans) and len(burst) == 104 * len(plans)
for r in matrix:
    # Independent schedule for a single job on an idle five-second scanner.
    ready, off, webhook = map(int, (r["ready_ms"], r["scan_offset_ms"], r["webhook_delay_ms"]))
    callback = math.inf if webhook < 0 else ready + webhook
    at = 10000 + off
    expected = []
    while at < callback:
        expected.append(at)
        if at >= ready:
            break
        ordinal = len(expected)
        step = {"FIXED_30": 30, "FIXED_10": 10, "EARLY_THEN_30": 5 if ordinal == 1 else 30,
                "EXTRA_IN_SLOT": {1: 5, 2: 25}.get(ordinal, 30),
                "GUARDED": {1: 5, 2: 25}.get(ordinal, 30)}[r["plan"]]
        at += step * 1000
    assert "|".join(map(str, expected)) == r["get_times_ms"], r
    assert int(r["visible_ms"]) == min(callback, at), r
    assert r["source"] == ("webhook" if callback <= at else "worker"), r
keys = ["group", "ready_ms", "scan_offset_ms", "webhook_delay_ms"]
for group in ("uniform", "boundary", "synthetic", "demo"):
    report(group, [r for r in matrix if r["group"] == group], keys)
report("bursts", burst, ["size", "pattern", "job", "ready_ms"])
if (base / "wall.csv").exists():
    wall = read("wall.csv")
    assert len(wall) == 2 * len(plans)
    print("\nwall clock (observed milliseconds, one pair per plan)")
    for plan in plans:
        pair = sorted((r for r in wall if r["plan"] == plan), key=lambda r: int(r["ready_ms"]))
        assert [int(r["ready_ms"]) for r in pair] == [11700, 35200]
        print(plan, *(r["upload_wait_observed_ms"] for r in pair), sum(int(r["gets"]) for r in pair))
