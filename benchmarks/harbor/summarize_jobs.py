"""Summarise Harbor jobs of Hao CLI runs, one row per attempt.

    python3 benchmarks/harbor/summarize_jobs.py benchmarks/harbor/jobs/<job> [<job> ...]

Reads only result.json and the agent's haocli.jsonl result line; prints a
markdown table plus totals. No network, no model calls.
"""
import glob
import json
import os
import sys


def attempt(trial_dir):
    result = json.load(open(os.path.join(trial_dir, "result.json")))
    exc = (result.get("exception_info") or {}).get("exception_type")
    reward = ((result.get("verifier_result") or {}).get("rewards") or {}).get("reward")
    final = {}
    log = os.path.join(trial_dir, "agent", "haocli.jsonl")
    compactions = 0
    if os.path.exists(log):
        for line in open(log, encoding="utf-8", errors="replace"):
            if '"type":"result"' in line:
                final = json.loads(line)
            elif '"type":"context_compacted"' in line:
                compactions += 1
    usage = final.get("usage") or {}
    context = final.get("context") or {}
    if exc == "AgentTimeoutError":
        outcome = "task timeout"
    elif exc and not final:
        outcome = exc
    elif reward == 1:
        outcome = "pass"
    else:
        outcome = "fail"
    return {
        "task": os.path.basename(trial_dir).rsplit("__", 1)[0],
        "outcome": outcome,
        "status": final.get("status"),
        "reason": final.get("reason"),
        "requests": final.get("model_requests"),
        "input": usage.get("input_tokens", 0),
        "cached": usage.get("cached_input_tokens", 0),
        "output": usage.get("output_tokens", 0),
        "seconds": (final.get("duration_ms") or 0) // 1000,
        "compactions": compactions,
        "offloads": context.get("offloads", 0),
        "saved": context.get("tokens_saved", 0),
    }


def main(jobs):
    for job in jobs:
        rows = sorted((attempt(d) for d in glob.glob(os.path.join(job, "*__*"))
                       if os.path.exists(os.path.join(d, "result.json"))), key=lambda r: r["task"])
        print(f"### {os.path.basename(job.rstrip('/'))}\n")
        print("| task | outcome | status / reason | requests | input | cached | output | s | compactions | offloads | est. tokens saved |")
        print("|---|---|---|---|---|---|---|---|---|---|---|")
        for r in rows:
            print(f"| {r['task']} | {r['outcome']} | {r['status']} / {r['reason']} | {r['requests']} | {r['input']:,} | "
                  f"{r['cached']:,} | {r['output']:,} | {r['seconds']} | {r['compactions']} | {r['offloads']} | {r['saved']:,} |")
        passed = sum(r["outcome"] == "pass" for r in rows)
        print(f"\npassed {passed}/{len(rows)}; input {sum(r['input'] for r in rows):,} "
              f"(cached {sum(r['cached'] for r in rows):,}); output {sum(r['output'] for r in rows):,}; "
              f"requests {sum(r['requests'] or 0 for r in rows)}; compaction events {sum(r['compactions'] for r in rows)}\n")


if __name__ == "__main__":
    main(sys.argv[1:])
