#!/usr/bin/env bash
# Small context-engineering ablation (2026-11-28): 5 tasks from the frozen
# Terminal-Bench 2.0 dev subset (subsets/tb20-dev30.txt), 1 attempt each,
# ctx-on then ctx-off, on one fixed commit and one model route.
#
#   ctx-on : everything on
#   ctx-off: --harness-disable context  (offload, trim, fold, clearing, summary,
#            runaway reminder). Skill / HAO.md progressive loading and the prompt
#            budget have no switch and are identical in both arms.
#
# Same for both arms: model magpie/workbuddy/deepseek-v4.1-flash, context budget
# 128k, --max-turns 150 --max-tokens 10000000, Hao CLI time limit 30m (what the
# recorded run used; run.sh now defaults evals to 2h, so it is pinned here),
# concurrency 2, task timeouts unchanged, no retries. Every attempt counts.
# Run from a clean checkout of the commit under test.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export HAOCLI_EVAL_JOBS_DIR="${HAOCLI_EVAL_JOBS_DIR:-$HERE/jobs}"
export HAOCLI_CONTEXT_BUDGET_TOKENS=128000
export HAOCLI_EVAL_TIMEOUT=30m
unset HTTPS_PROXY HTTP_PROXY https_proxy http_proxy

TASKS=(openssl-selfsigned-cert git-leak-recovery build-pov-ray mteb-leaderboard db-wal-recovery)
args=()
for t in "${TASKS[@]}"; do args+=(-i "$t" -i "*/$t"); done

HAOCLI_EVAL_LABEL=ctx-on-ablate5 HAOCLI_EXTRA_ARGS="--max-turns 150 --max-tokens 10000000" \
  "$HERE/run.sh" custom -d terminal-bench@2.0 "${args[@]}" -k 1
HAOCLI_EVAL_LABEL=ctx-off-ablate5 HAOCLI_EXTRA_ARGS="--max-turns 150 --max-tokens 10000000 --harness-disable context" \
  "$HERE/run.sh" custom -d terminal-bench@2.0 "${args[@]}" -k 1
