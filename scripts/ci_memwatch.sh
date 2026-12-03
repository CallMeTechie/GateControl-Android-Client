#!/usr/bin/env bash
# TEMPORARY diagnosis: runner memory during the Gradle build.
# start: print the machine, then log memory + biggest processes every 30 s.
# report: print the log and a summary.
LOG="${RUNNER_TEMP:-/tmp}/memwatch.log"
case "$1" in
  start)
    echo "nproc=$(nproc) ImageVersion=${ImageVersion:-?}"
    free -m
    head -n 16 /proc/meminfo
    swapon --show
    echo "swappiness=$(cat /proc/sys/vm/swappiness)"
    lscpu | grep -E "Model name|^CPU\(s\)"
    df -h / /mnt 2>/dev/null
    nohup bash -c '
      while true; do
        echo "=== $(date -u +%H:%M:%S)"
        free -m | sed -n 2,3p
        echo "vm: $(vmstat -S M 1 2 | tail -n1)"
        ps -eo rss=,args= --sort=-rss | head -n 6 | awk '"'"'{
          a=$0; name=$2
          if (a ~ /while true/) next
          if (a ~ /GradleDaemon/) name="GradleDaemon"
          else if (a ~ /KotlinCompileDaemon/) name="KotlinCompileDaemon"
          else if (a ~ /GradleWorkerMain/) name="GradleWorkerMain"
          else if (a ~ /GradleWrapperMain/) name="GradleWrapperMain(client)"
          else if (a ~ /qemu|emulator/) name="emulator"
          x=""; if (match(a, /-Xmx[0-9]+[mMgG]/)) x=substr(a, RSTART, RLENGTH)
          printf "%6d MB  %s %s\n", $1/1024, name, x }'"'"'
        for k in GradleDaemon KotlinCompileDaemon GradleWorkerMain; do
          for pid in $(pgrep -f "$k" | grep -v "^$$\$"); do
            l=$("${JAVA_HOME:-/usr}/bin/jstat" -gcutil "$pid" 2>/dev/null | tail -n1) || continue
            [ -n "$l" ] && echo "gc: $k $l"
          done
        done
        sleep 30
      done' > "$LOG" 2>&1 &
    echo "memwatch pid $!"
    ;;
  report)
    cat "$LOG" 2>/dev/null || echo "no log"
    df -h / /mnt 2>/dev/null
    echo "--- summary"
    awk '/^Mem:/{u=$3; if(u>mu)mu=u} /^Swap:/{s=$3; if(s>ms)ms=s} END{print "max used RAM MB:", mu+0, " max used swap MB:", ms+0}' "$LOG"
    awk '/^vm:/ {si+=$8; so+=$9; n++; if($17>mwa)mwa=$17} END{print "samples:", n, " sum si MB/s:", si, " sum so MB/s:", so, " max wa%:", mwa+0}' "$LOG"
    ;;
esac
