#!/bin/bash
# Canary witness: why did the test daemon die? Runs on the HOST (no docker plugin),
# after the test step (win or lose), reading the mounted gradle-home and the colima
# VM. Lives in a script so Buildkite's pipeline-upload interpolation cannot touch
# the $VARS (a YAML command: block would substitute $GH to "" at upload time).
set -u
GH=/Volumes/ORICO/bklinuxla/gradle-home
echo "=== gradle daemon logs"
ls -lt "$GH"/daemon/*/daemon-*.out.log 2>/dev/null | head -3 || true
tail -50 "$(ls -t "$GH"/daemon/*/daemon-*.out.log 2>/dev/null | head -1)" 2>/dev/null || echo "(no daemon log)"
echo "=== VM memory samples"
cat "$GH/vm-mem.log" 2>/dev/null || echo "(no vm-mem.log)"
echo "=== hs_err files"
ls -lt "$GH"/hs_err_pid*.log 2>/dev/null || echo "(none)"
tail -60 "$(ls -t "$GH"/hs_err_pid*.log 2>/dev/null | head -1)" 2>/dev/null || true
echo "=== per-JVM RSS inside the VM (heap cap vs outside-heap growth)"
env COLIMA_HOME=/Volumes/ORICO/bklinuxla/.colima /opt/homebrew/bin/colima ssh -- \
  "ps -eo rss,comm,args | grep -E 'java' | grep -v grep | awk '{printf \"%.1f MB  %s\\n\", \$1/1024, \$3}'" 2>/dev/null || echo "(ps failed)"
echo "=== dmesg from the VM"
env COLIMA_HOME=/Volumes/ORICO/bklinuxla/.colima /opt/homebrew/bin/colima ssh -- sudo dmesg 2>/dev/null | grep -iE 'oom|killed process' | tail -20 || echo "(no dmesg lines)"
