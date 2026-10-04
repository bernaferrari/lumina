#!/usr/bin/env bash
# Keep development builds responsive; callers can choose a different explicit limit.
LUMINA_BUILD_JOBS="${LUMINA_BUILD_JOBS:-2}"
if [[ ! "$LUMINA_BUILD_JOBS" =~ ^[1-9][0-9]*$ ]] || ((LUMINA_BUILD_JOBS > 256)); then
  echo "error: LUMINA_BUILD_JOBS must be an integer between 1 and 256" >&2
  return 2
fi
export LUMINA_BUILD_JOBS
