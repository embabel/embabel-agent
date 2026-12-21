#!/usr/bin/env python3
"""Generate deterministic synthetic holdouts and independently solved reports."""
import json
from pathlib import Path
import random
import runpy

solve = runpy.run_path(str(Path(__file__).with_name("check-change-pilot.py")))["solve"]
JOBS = ("RECOVERY", "REGIONAL", "CAPACITY")


def portfolio(seed):
    rng = random.Random(8700 + seed)
    customers = [f"U{seed + 1}{i:02}" for i in range(8)]
    rng.shuffle(customers)
    regions = [
        ["amber", "amber", "amber", "blue", "blue", "blue", "blue", "amber"],
        ["amber", "blue", "cyan", "amber", "blue", "cyan", "amber", "cyan"],
        ["amber", "blue", "cyan", "amber", "blue", "cyan", "amber", "blue"],
        ["amber", "blue", "amber", "blue", "amber", "blue", "amber", "blue"],
        ["amber", "blue", "cyan", "amber", "blue", "cyan", "amber", "blue"],
        ["amber", "blue", "cyan", "amber", "blue", "cyan", "amber", "blue"],
    ][seed]
    # Drops are in percent; 30 is deliberately excluded.
    drops = [
        [55, 45, 35, 50, 60, 40, 30, 65],
        [40, 65, 50, 45, 35, 55, 30, 60],
        [65, 60, 55, 45, 40, 35, 30, 50],
        [45, 65, 50, 40, 35, 55, 30, 60],
        [30, 25, 15, 0, 20, 10, 30, 5],
        [55, 50, 45, 40, 35, 60, 65, 30],
    ][seed]
    spending, options = [], []
    for i, customer in enumerate(customers):
        mean = 1800 + 200 * seed + 100 * i
        variation = [35 + i, -25 - i, 50, -60, 20, -20]
        prior = [mean + v for v in variation]
        deadline = 2 + (i + seed) % 4
        spending.append(dict(customer=customer, region=regions[i], prior=prior,
                             current=mean * (100 - drops[i]) // 100, deadline=deadline))
        # Shared best SKU forces a tradeoff. Equal margins exercise SKU tie breaks.
        shared = "SHARED" if seed != 5 else f"COMMON-{i}"
        options.extend([
            dict(customer=customer, sku=shared, margin=80 + 5 * (i % 3), days=deadline, units=2),
            dict(customer=customer, sku=f"ALT-{i}", margin=50, days=deadline - 1, units=1),
            dict(customer=customer, sku=f"BET-{i}", margin=50, days=deadline, units=3),
            dict(customer=customer, sku=f"LATE-{i}", margin=120, days=deadline + 1, units=1),
            dict(customer=customer, sku=f"LOW-{i}", margin=19, days=1, units=1),
            dict(customer=customer, sku=f"OUT-{i}", margin=110, days=1, units=0),
        ])
        if (seed == 5 and i != 0) or (seed == 2 and i in (1, 3)):
            # Some customers have no feasible replacement. The final portfolio
            # keeps only one feasible customer, making a distinct pair impossible.
            options = [o for o in options if o["customer"] != customer
                       or o["sku"].startswith(("LATE-", "LOW-", "OUT-"))]
    blocked = [customers[7]] if seed in (0, 2) else [customers[6]] if seed == 1 else []
    rng.shuffle(spending)
    rng.shuffle(options)
    data = dict(name=f"HOLDOUT_{seed + 1}", spending=spending, blocked=blocked, options=options)
    data["expected"] = {job: {"rows": solve(job, data)} for job in JOBS}
    return data


def main():
    fixtures = [portfolio(seed) for seed in range(6)]
    assert all(sum(a["prior"]) % 6 == 0 and min(a["prior"]) > 0 for f in fixtures for a in f["spending"])
    assert not fixtures[4]["expected"]["RECOVERY"]["rows"]
    assert fixtures[5]["expected"]["RECOVERY"]["rows"] and not fixtures[5]["expected"]["CAPACITY"]["rows"]
    assert len({json.dumps(f["expected"], sort_keys=True) for f in fixtures}) == 6
    print(json.dumps(fixtures, separators=(",", ":")))


if __name__ == "__main__":
    main()
