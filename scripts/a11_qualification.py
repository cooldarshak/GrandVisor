"""Report independent A11 cells. Each input represents a single physical playback session."""
import argparse
import json
from collections import defaultdict
from pathlib import Path
from a7_camera_evidence import lines, report, cohort, ms


CELLS = {(surface, route, secure, live)
         for surface, local in (("MOBILE", "PHONE"), ("TV", "TV"))
         for route in (local, "GOOGLE", "GRANDVISOR")
         for secure in (True, False) for live in (True, False)}


def evaluate(source):
    sessions = {}
    route = set()
    for line in source:
        if line.startswith("A7_SUITE "):
            try:
                checkpoint = json.loads(line[9:])
                identity = tuple(checkpoint[name] for name in ("surface", "route", "secure", "live"))
                if all(type(v) is bool for v in identity[2:]) and identity in CELLS:
                    route.add(identity)
                else:
                    return None, {}
            except (KeyError, ValueError, TypeError):
                pass
        if not line.startswith("A7_EXPERIMENT "):
            continue
        try:
            run = json.loads(line[14:])
            if run["mode"] != "OBSERVE" or run.get("ownerProbe") is not None or type(run["run"]) is not int:
                continue
            if any(type(run[field]) is not bool for field in ("secure", "live", "remote")):
                continue
            key = (run["run"], run["route"], run["secure"], run["live"], run["remote"])
            rows = run["picks"]
            if not isinstance(rows, list) or len(rows) > 30 or not all(isinstance(r, dict) for r in rows):
                continue
            if len(rows) >= len(sessions.get(key, [])):
                sessions[key] = rows
        except (KeyError, TypeError, ValueError):
            continue
    if len(route) != 1:
        return None, {}
    cell, = route
    grouped = defaultdict(list)
    for (_, owner, secure, live, remote), rows in sessions.items():
        if (owner, secure, live) != cell[1:] or type(remote) is not bool:
            continue
        for row in rows:
            controller = row.get("controller")
            if controller not in ("PICKER", "DIRECTOR"):
                continue
            # Count missing and unconfirmed observations. Never promote a
            # sender report, script-only comparison arm or preparation hit.
            cold = (row.get("coldCamera") is True and row.get("missing") == "MASTER" and
                    row.get("history") == "UNSEEN_IN_EPOCH" and row.get("prepMs") == 0 and
                    row.get("category") == "FRESH_NETWORK")
            qualified = (not remote and owner in ("PHONE", "TV") and row.get("steady") is True and
                         row.get("verified") is True and row.get("qualification") == "VERIFIED")
            value = row.get("withPreparationMs")
            elapsed = row.get("motionMs")
            clock = ("CHOICE_TO_CONFIRMED_MOTION" if controller == "PICKER"
                     else "DETECTION_TO_CONFIRMED_MOTION")
            proven = qualified and row.get("motionClock") == clock and ms(value) and ms(elapsed) and value >= elapsed
            grouped[controller].append((cold, value if proven else None))
    return cell, grouped


def summarize(exports):
    cells = defaultdict(list)
    seen = set()
    invalid = 0
    for path in exports:
        # Deduplicate rotated copies using the suite identity. Never count
        # multiple suite runs inside one export as independent sessions.
        data = report(lines([path]))
        cell, grouped = evaluate(lines([path]))
        ids = set()
        for line in lines([path]):
            if line.startswith("A7_SUITE "):
                try:
                    serial = json.loads(line[9:])["id"]
                    if type(serial) is int:
                        ids.add(serial)
                except (ValueError, TypeError, KeyError):
                    pass
        if not cell or not ids or ids & seen:
            invalid += 1
            continue
        seen.update(ids)
        suites = data.get("automaticSuites") or []
        healthy = bool(suites) and data["observedSessionFlags"] == [] and all(
            s["complete"] and s["sampleWarnings"] == s["interruptions"] == 0 for s in suites)
        for controller in ("PICKER", "DIRECTOR"):
            cells[cell + (controller,)].append((healthy, grouped.get(controller, [])))
    results = []
    for key, samples in sorted(cells.items()):
        times = [(v, healthy, None) for healthy, rows in samples for cold, v in rows if cold]
        summary = cohort(times)
        contributing = sum(any(cold and ms(v) for cold, v in rows) for _, rows in samples)
        incomplete = sum(not healthy or not rows or any(v is None for _, v in rows) for healthy, rows in samples)
        results.append(dict(surface=key[0], route=key[1], secure=key[2], live=key[3], controller=key[4],
                            sessions=len(samples), sessionsWithCold=contributing, incomplete=incomplete,
                            cold=summary, sampleMinimum=contributing >= 3 and summary["moving"] >= 30,
                            allObservedColdUnder700=bool(times) and not incomplete and
                            summary["under700Continuous"] == len(times)))
    # Keep every required destination visible. The timing report cannot on
    # its own close a cell, even when both controller minima are reached.
    ledger = []
    for cell in sorted(CELLS):
        pending = [ctl for ctl in ("PICKER", "DIRECTOR") if not any(
            (r["surface"], r["route"], r["secure"], r["live"]) == cell and r["controller"] == ctl and
            r["sampleMinimum"] and r["allObservedColdUnder700"] for r in results)]
        ledger.append(dict(surface=cell[0], route=cell[1], secure=cell[2], live=cell[3],
                           timingPending=pending, physicalReviewRequired=True))
    return dict(duplicateOrAmbiguous=invalid, cells=results, ledger=ledger)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("exports", nargs="+", type=Path, help="one same-build, same-model session per file")
    parser.add_argument("--a12", action="store_true", help="cross-check structured A12 ZIP exports")
    args = parser.parse_args()
    if args.a12:
        from a12_qualification import summarize as summarize_a12
        print(json.dumps(summarize_a12(args.exports), indent=2))
    else:
        print(json.dumps(summarize(args.exports), indent=2))
