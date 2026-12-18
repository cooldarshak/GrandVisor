"""Summarize actual completed GitHub Actions job timestamps, not summed test time.
Input is a GitHub Actions jobs API response (or paginated --slurp JSON).
No network access or workflow dispatch; use only after a run is authorized.
"""
import argparse
import datetime as dt
import json
from pathlib import Path


def summarize(data):
    pages = data if isinstance(data, list) else [data]
    jobs = [j for page in pages for j in page["jobs"]]
    if not jobs or len({j["id"] for j in jobs}) != len(jobs):
        raise ValueError("Missing or duplicate jobs")
    if any(j.get("status") != "completed" or j.get("conclusion") != "success"
           or not j.get("started_at") or not j.get("completed_at") for j in jobs):
        raise ValueError("Incomplete, failed, cancelled or skipped job inventory; no successful timing claim")
    def timestamp(value):
        return dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    intervals = [(timestamp(j["started_at"]), timestamp(j["completed_at"])) for j in jobs]
    if any(b < a for a, b in intervals):
        raise ValueError("Invalid job interval")
    return {
        "job_count": len(jobs),
        "elapsed_job_window_seconds": (max(b for a, b in intervals) - min(a for a, b in intervals)).total_seconds(),
        "summed_job_seconds": sum((b - a).total_seconds() for a, b in intervals),
        "jobs": [{"id": j["id"], "name": j["name"], "seconds": (b-a).total_seconds()}
                 for j, (a, b) in zip(jobs, intervals)],
        "limitations": "Job-window elapsed excludes queue time before first job. Compare only successful runs with matching SHA, exact APK identity and equivalent gate inventory."
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jobs_json", type=Path)
    args = parser.parse_args()
    print(json.dumps(summarize(json.loads(args.jobs_json.read_text())), indent=2))
