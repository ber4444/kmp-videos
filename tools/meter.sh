#!/usr/bin/env bash
# Record what the Android app downloads in each playback state, and print the rates.
#
#   tools/meter.sh                 # record; type a state as the phone enters it
#   tools/meter.sh --summary FILE  # print the rates of an earlier recording
#
# Needs a phone on adb, running a build made with -PplaybackMeter=true (PlaybackMeter.kt):
#
#   ./gradlew :androidApp:assembleRelease -PplaybackMeter=true -PversionCode=<above the installed one>
#
# At the prompt, type v (visible), p (picture-in-picture), h (hidden), c (car) or any other
# name, as the phone enters that state; type it again for another run. x ends a run without
# starting one, for example to set up the next state. q, or the end of the input, stops.
# The first SETTLE seconds (default 10) of a run are dropped.
#
# The player fills its buffer in a burst as it starts, then loads a segment at a time. On a
# low-RAM phone, and in builds from before #162, it loads the ladder in bursts throughout,
# and a rate over an arbitrary window is mostly luck. Two rates are printed:
#   received  all the app received (TCP/IP overhead and all): the mean of the samples, less
#             any that reach back into the settling time. 90 s in a state is enough. With
#             bursts, it is taken from the first refill of the buffer to the last one in the
#             run. That needs two refills, so stay in a state for 3 minutes.
#   stream    the bits in the segments loaded, per second of playing time they hold.
# With steady playback the two agree to within a few percent. If they don't, something else
# was downloading, or the network was too slow to fill the buffer.
#
# Each run also gets the stalls it had: how many, the seconds the picture was frozen (counted
# only after the settling time; set SETTLE=0 to count from the mark), and the heights of the
# variants it froze on. A stall is a wait for media after the item had played; the wait as an
# item opens, or after a seek, is not one.
set -euo pipefail

settle="${SETTLE:-10}"

summary() {
  awk -v settle="$settle" -v period=10 '
    function value(key,   i) {
      for (i = 1; i <= NF; i++) if (index($i, key "=") == 1) return substr($i, length(key) + 2)
      return "-"
    }
    function note(list, item) {
      return index(" " list " ", " " item " ") ? list : (list == "" ? item : list " " item)
    }
    function median(values, n,   i, j, v) {
      for (i = 2; i <= n; i++) {
        v = values[i]
        for (j = i - 1; j >= 1 && values[j] > v; j--) values[j + 1] = values[j]
        values[j + 1] = v
      }
      return n % 2 ? values[(n + 1) / 2] : (values[n / 2] + values[n / 2 + 1]) / 2
    }
    function heights(run,   i, out) {
      for (i = 1; i <= seen[run]; i++) out = out (i > 1 ? " " : "") order[run, i] "x" loads[run, order[run, i]]
      return out == "" ? "none" : out
    }
    function row(name, cycles, received, stream, stalls, frozen, frozeOn, item, video, loaded) {
      printf "%-14s %6s %13s %11s %6s %8s  %-10s %-12s %-7s %s\n", \
        name, cycles, received, stream, stalls, frozen, frozeOn, item, video, loaded
    }
    # Adds the frozen time of the open stall, up to now, to the run it falls in.
    function closeStall(now,   start) {
      if (!run || stalledAt == "") return
      start = stalledAt > from ? stalledAt : from
      if (now > start) {
        stalls[run]++; frozen[run] += now - start
        frozeOn[run] = note(frozeOn[run], stallHeight == "-" ? "audio" : stallHeight "p")
      }
    }
    { lastTime = $1 + 0 }
    # The longest the run went without loading anything, counted up to now.
    function idle(now) {
      if (run && now >= from) {
        if (now - lastLoad[run] > longestIdle[run]) longestIdle[run] = now - lastLoad[run]
        lastLoad[run] = now
      }
    }
    $2 == "MARK" {
      idle($1)
      closeStall($1 + 0)
      if ($3 == "x") { run = 0; next }
      run = ++runs; state[run] = $3; from = $1 + settle; lastLoad[run] = from
      if (!($3 in runsOf)) states[++stateCount] = $3
      runsOf[$3]++
      next
    }
    # Before the settling-time filter: a stall can start before a run counts and end in it.
    / stall state=start / { stalledAt = $1 + 0; stallHeight = value("height"); next }
    / stall state=end / { closeStall($1 + 0); stalledAt = ""; next }
    !run || $1 < from { next }
    / rate kbps=/ {
      item[run] = note(item[run], value("loaded")); video[run] = note(video[run], value("video"))
      # A sample covers the period before it (PlaybackMeter.SAMPLE_PERIOD), so the first one
      # after the settling time still has the opening burst in it.
      if (value("kbps") != "-" && $1 - period >= from) { samples[run]++; sampled[run] += value("kbps") }
    }
    / refill rx=/ {
      if (!refills[run]++) { firstAt[run] = value("at"); firstRx[run] = value("rx") }
      lastAt[run] = value("at"); lastRx[run] = value("rx")
    }
    / load end=/ {
      idle($1)
      height = value("height") == "-" ? "audio/unnamed" : value("height") "p"
      if (!((run, height) in loads)) order[run, ++seen[run]] = height
      loads[run, height]++
      if (value("end") == "completed" && value("ms") > 0) { bytes[run] += value("bytes"); ms[run] += value("ms") }
    }
    END {
      if (!runs) { print "No states were typed, so there is nothing to sum up."; exit }
      closeStall(lastTime)
      row("state", "cycles", "received kbps", "stream kbps", "stalls", "frozen s", "froze on", "item", "video", "segments loaded")
      for (s = 1; s <= stateCount; s++) {
        name = states[s]; nth = 0; nr = 0; ns = 0; nf = 0
        for (r = 1; r <= runs; r++) {
          if (state[r] != name) continue
          nth++; received = "-"; stream = "-"
          if (refills[r] > 1) {
            received = int((lastRx[r] - firstRx[r]) * 8 / (lastAt[r] - firstAt[r]) + 0.5)
          } else if (!refills[r] && samples[r] && longestIdle[r] < 6) {
            received = int(sampled[r] / samples[r] + 0.5)
          }
          if (received != "-") allReceived[++nr] = received
          if (ms[r]) { stream = int(bytes[r] * 8 / ms[r] + 0.5); allStream[++ns] = stream }
          frozenS = sprintf("%.1f", frozen[r] + 0); allFrozen[++nf] = frozen[r] + 0
          row(name " #" nth, refills[r] ? refills[r] - 1 : 0, received, stream, stalls[r] + 0, frozenS, \
            frozeOn[r] == "" ? "-" : frozeOn[r], item[r], video[r], heights(r))
        }
        if (nth > 1) row(name " median", "", nr ? median(allReceived, nr) : "-", ns ? median(allStream, ns) : "-", \
          "", sprintf("%.1f", median(allFrozen, nf)), "", "", "", "")
      }
    }
  ' "$1"
}

if [[ "${1:-}" == "--summary" ]]; then
  summary "${2:?usage: tools/meter.sh --summary FILE}"
  exit
fi

log="${METER_LOG:-$(mktemp -t apollo-meter)}"
# The phone's clock, because the log lines carry it.
phone_time() { adb shell date +%s | tr -d '\r'; }

: > "$log"
adb logcat -v epoch -T "$(phone_time).000" -s ApolloMeter:I >> "$log" &
logcat=$!
trap 'kill "$logcat" 2>/dev/null || true' EXIT

echo "Recording to $log"
while read -r -p "state (v/p/h/c, x, q): " typed; do
  case "$typed" in
    "") continue ;;
    q) break ;;
    v) typed=visible ;;
    p) typed=pip ;;
    h) typed=hidden ;;
    c) typed=car ;;
  esac
  echo "$(phone_time) MARK ${typed// /-}" >> "$log"
done
echo
summary "$log"
