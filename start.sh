#!/usr/bin/env bash
# One command that gets the whole Quorum demo ready.
#   ./start.sh            fast (for the review): starts the images that are already built
#   ./start.sh --rebuild  full fresh build; needs internet and 6 GB free
#   ./start.sh --no-seed  without the demo drives, timetable, shortlist and attendance
# EVERY run starts from empty: it deletes this project's volumes (docker compose down -v).
# No prompts. Safe to run again. Full output: logs/start-<time>.log
# Exits non-zero only when the core services are not running at the end.
set -uo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Pinned, so run.sh and every copy of this repo act on the same containers and images
export COMPOSE_PROJECT_NAME=odattendence
export GIT_TERMINAL_PROMPT=0
DEMO=import-service/samples/demo
SEMESTER=2026-27-ODD
EXPECT_CLASHES=28
EXPECT_ODS=23
LIVE_ROOM=C-302
LIVE_DEVICE=PHONE-C302
APP=com.quorum.reader
READER=hardware/android-nfc-reader
TOPICS="drive-events import-events clash-events checkin-events od-events correction-events"
UI_IMAGE=provectuslabs/kafka-ui:latest
UI_NAME=quorum-kafka-ui
HEALTH_TIMEOUT=300

REBUILD=no
SEED=yes
LIVE=""            # set once the Live demo session exists
PHONE=no
RESULTS=()

say()  { printf '%s\n' "$*" | tee -a "$LOG"; }
step() { say ""; say "== $*"; }
ok()   { say "  ✓ $*"; RESULTS+=("✓ $*"); }
bad()  { say "  ✗ $*"; RESULTS+=("✗ $*"); }
info() { say "    $*"; }
dc()   { docker compose --project-directory "$ROOT" "$@"; }
quiet() { "$@" >>"$LOG" 2>&1 </dev/null; }

summary() { # summary <headline> <next step...>
  local line
  say ""
  say "┌──────────────────────────────────────────────────────────────"
  say "│ QUORUM: $1"
  say "├──────────────────────────────────────────────────────────────"
  for line in "${RESULTS[@]}"; do say "│ $line"; done
  say "├──────────────────────────────────────────────────────────────"
  say "│ Console   http://localhost:5173"
  say "│ Kafka UI  http://localhost:8080"
  say "│ Log       $LOG"
  say "├──────────────────────────────────────────────────────────────"
  shift
  say "│ Next:"
  for line in "$@"; do say "│   $line"; done
  say "└──────────────────────────────────────────────────────────────"
}

# Ends the run because the core services are not up.
stop() {
  bad "$1"
  shift
  summary "NOT READY" "$@"
  exit 1
}

# ---------- 1. preflight ----------

preflight() {
  step "1. Preflight"
  local tool branch counts ahead behind free need image missing=""

  for tool in git docker curl jq python3 lsof; do
    command -v $tool >/dev/null || stop "$tool is not installed" "Install $tool, then run ./start.sh again"
  done
  grep -q '^DB_PASSWORD=.' .env 2>/dev/null || stop "no .env with DB_PASSWORD" "cp .env.example .env, set DB_PASSWORD, run ./start.sh again"

  branch=$(git rev-parse --abbrev-ref HEAD)
  [ "$branch" = main ] || stop "on branch $branch, not main" "Commit or stash your work, then: git switch main"

  local online=yes
  quiet timeout 20 git fetch origin main || online=no
  counts=$(git rev-list --left-right --count HEAD...origin/main)
  ahead=${counts%%[[:space:]]*}
  behind=${counts##*[[:space:]]}
  if [ "$online" = no ]; then
    [ "$REBUILD" = no ] || stop "offline: --rebuild downloads Maven, npm and pip packages" "Connect to the internet, or run ./start.sh without --rebuild"
    ok "on main (warning: offline, could not compare with origin)"
  elif [ "$behind" != 0 ]; then
    quiet git merge --ff-only origin/main \
      || stop "main is $behind behind origin and cannot be fast-forwarded" "git status, then bring main up to date by hand"
    ok "on main, pulled $behind new commit(s)"
    [ "$REBUILD" = yes ] || info "warning: the images may be older than this code; ./start.sh --rebuild updates them"
  elif [ "$ahead" != 0 ]; then
    ok "on main (warning: $ahead commit(s) not pushed to origin)"
  else
    ok "on main, up to date with origin"
  fi
  [ -z "$(git status --porcelain --untracked-files=no)" ] || info "warning: uncommitted changes to tracked files"

  quiet docker info || stop "Docker is not running" "sudo systemctl start docker, then run ./start.sh again"
  ok "Docker is running"

  need=4
  [ "$REBUILD" = no ] || need=6
  free=$(df --output=avail -k / | tail -1)
  # A rebuild drops the build cache anyway, and the last rebuild left about 2 GB of it
  if [ "$REBUILD" = yes ] && [ "$free" -lt $((need * 1024 * 1024)) ]; then
    quiet docker builder prune -af
    free=$(df --output=avail -k / | tail -1)
  fi
  [ "$free" -ge $((need * 1024 * 1024)) ] \
    || stop "$(gb "$free") GB free on /, need $need GB" "Free some space on / (docker system df shows what Docker uses)"
  ok "$(gb "$free") GB free on / (need $need)"

  # Checked before anything is stopped: without its images the fast mode cannot come back up
  if [ "$REBUILD" = no ]; then
    for image in $(dc config --images 2>>"$LOG"); do
      docker image inspect "$image" >/dev/null 2>&1 || missing="$missing $image"
    done
    [ -z "$missing" ] || stop "images not built:$missing" "./start.sh --rebuild"
    ok "all images are there"
  fi

  if command -v adb >/dev/null; then
    timeout 20 adb start-server >/dev/null 2>&1 </dev/null
    [ "$(timeout 5 adb get-state 2>/dev/null </dev/null)" = device ] && PHONE=yes
  fi
  if [ $PHONE = yes ]; then ok "phone plugged in"; else info "warning: adb sees no phone (plug it in, unlock it, allow USB debugging)"; fi
}

gb() { awk -v k="$1" 'BEGIN { printf "%.1f", k / 1048576 }'; }

# ---------- 2. stop everything ----------

listening() { [ -n "$(ss -Hltn "sport = :$1")" ]; }

free_port() {
  local port=$1 id pid
  for id in $(docker ps -q --filter "publish=$port"); do
    info "port $port: stopping container $(docker inspect -f '{{.Name}}' "$id")"
    quiet docker stop "$id"
  done
  # Without root, lsof lists only your own processes: a system service such as mysqld is never killed
  for pid in $(lsof -t -iTCP:"$port" -sTCP:LISTEN 2>/dev/null); do
    info "port $port: stopping $(ps -o comm= -p "$pid") (pid $pid)"
    kill "$pid" 2>/dev/null
    for _ in 1 2 3 4 5 6 7 8 9 10; do kill -0 "$pid" 2>/dev/null || break; sleep 0.5; done
    kill -9 "$pid" 2>/dev/null
  done
}

stop_everything() {
  step "2. Stop everything"
  local port mysql_port
  # Not a compose service, but it sits on the compose network and would keep it alive
  if docker inspect $UI_NAME >/dev/null 2>&1; then quiet docker rm -f $UI_NAME; fi
  quiet dc down -v --remove-orphans || stop "docker compose down failed" "Read the end of the log"

  mysql_port=$(sed -n 's/^MYSQL_HOST_PORT=\([0-9]*\).*/\1/p' .env | tail -1)
  mysql_port=${mysql_port:-3306}
  for port in 5173 8081 8082 8083 8084 8090 3306 9092 8080 "$mysql_port"; do free_port "$port"; done
  for port in 5173 8081 8082 8083 8084 8090 9092 "$mysql_port"; do
    listening "$port" && stop "port $port is still in use by a process this user may not stop" "sudo ss -ltnp 'sport = :$port' shows it"
  done
  if [ "$mysql_port" != 3306 ] && listening 3306; then
    info "port 3306 belongs to the system MySQL: left alone, Quorum uses $mysql_port"
  fi
  ok "old containers, volumes and dev servers stopped"
}

# ---------- 3. rebuild ----------

rebuild() {
  step "3. Rebuild"
  local ids try
  ids=$(docker images -q --filter "label=com.docker.compose.project=$COMPOSE_PROJECT_NAME" | sort -u)
  # shellcheck disable=SC2086
  if [ -n "$ids" ]; then quiet docker rmi -f $ids; fi
  quiet docker builder prune -af
  info "old images and build cache removed: $(gb "$(df --output=avail -k / | tail -1)") GB free. Building takes some minutes."
  for try in 1 2 3; do # Maven Central fails now and then; a retry continues from the cache
    if quiet dc build; then
      ok "images built"
      return
    fi
    info "build attempt $try failed"
  done
  say "$(tail -20 "$LOG")"
  stop "docker compose build failed 3 times" "Read the log, then ./start.sh --rebuild again"
}

# ---------- 4. start ----------

service_state() { # "ready" or a short reason
  local id s code health
  id=$(dc ps -aq "$1" 2>/dev/null | head -1)
  [ -n "$id" ] || { echo "not created"; return; }
  read -r s code health < <(docker inspect -f '{{.State.Status}} {{.State.ExitCode}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$id")
  case "$1 $s $code $health" in
    "kafka-init exited 0 "*) echo ready ;;
    "kafka-init "*) echo "$s (exit code $code)" ;;
    *" running "*" healthy" | *" running "*" none") echo ready ;;
    *) echo "$s, health $health" ;;
  esac
}

not_ready() {
  local s state
  for s in $SERVICES; do
    state=$(service_state "$s")
    [ "$state" = ready ] || printf '%s: %s\n' "$s" "$state"
  done
}

start_core() {
  step "4. Start and wait until healthy"
  local deadline=$((SECONDS + HEALTH_TIMEOUT)) down line name topic topics missing=""
  SERVICES=$(dc config --services 2>>"$LOG")
  quiet timeout $HEALTH_TIMEOUT docker compose --project-directory "$ROOT" up -d --no-build
  while down=$(not_ready); [ -n "$down" ] && [ $SECONDS -lt $deadline ]; do sleep 3; done
  if [ -n "$down" ]; then
    while IFS= read -r line; do
      name=${line%%:*}
      bad "$line"
      say "$(dc logs --no-color --no-log-prefix --tail 20 "$name" 2>&1 | sed 's/^/      /')"
    done <<<"$down"
    stop "not every core service is up" "The log lines above say why; then ./start.sh again"
  fi
  ok "all services healthy ($(echo "$SERVICES" | wc -w))"

  topics=$(dc exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --list 2>>"$LOG" </dev/null)
  for topic in $TOPICS; do
    for name in "$topic" "$topic.DLT"; do grep -qx "$name" <<<"$topics" || missing="$missing $name"; done
  done
  if [ -z "$missing" ]; then ok "Kafka topics, including correction-events"; else bad "Kafka topics missing:$missing"; fi

  if docker image inspect $UI_IMAGE >/dev/null 2>&1 \
      && quiet docker run -d --name $UI_NAME --network ${COMPOSE_PROJECT_NAME}_default -p 127.0.0.1:8080:8080 \
        -e KAFKA_CLUSTERS_0_NAME=quorum -e KAFKA_CLUSTERS_0_BOOTSTRAPSERVERS=kafka:29092 $UI_IMAGE \
      && within 90 curl -fs -o /dev/null http://localhost:8080; then
    ok "Kafka UI"
  else
    bad "Kafka UI did not start (the demo works without it; image: docker pull $UI_IMAGE)"
  fi
}

# within <seconds> <command...>: true as soon as the command succeeds
within() {
  local deadline=$((SECONDS + $1))
  shift
  until "$@" 2>/dev/null; do
    [ $SECONDS -lt $deadline ] || return 1
    sleep 1
  done
}

# ---------- 5. seed ----------

# TEMPORARY auth headers, until Quorum has a real login
post() {
  printf 'POST %s\n' "$*" >>"$LOG"
  curl -sS --fail-with-body -m 30 -H 'X-User-Id: start-sh' -H 'X-User-Role: COORDINATOR' "$@" 2>>"$LOG" | tee -a "$LOG"
}
create() { post -H 'Content-Type: application/json' "$1" -d "$2" | jq -er .id 2>>"$LOG"; }
upload() { # upload <kind> <file> <field=value>: every row must be accepted and published
  post "http://localhost:8090/imports/$1" -F "file=@$DEMO/$2" -F "$3" \
    | jq -e '.status == "PUBLISHED" and .rejectedCount == 0' >>"$LOG" 2>&1
}
new_session() { create "http://localhost:8081/rounds/$1/sessions" "{\"date\":\"$TODAY\",\"startTime\":\"$2\",\"endTime\":\"$3\",\"room\":\"$4\"}"; }
new_drive() { create http://localhost:8081/drives "{\"companyName\":\"$1\",\"driveDate\":\"$TODAY\",\"startTime\":\"$2\",\"endTime\":\"$3\",\"venue\":\"Main Block\"}"; }
new_round() { create "http://localhost:8081/drives/$1/rounds" "{\"name\":\"$2\",\"sequence\":1}"; }
count() { curl -fsS -m 10 "$1" 2>/dev/null | jq -r "$2" 2>/dev/null; }
is() { [ "$(count "$1" "$2")" = "$3" ]; } # is <url> <jq filter> <expected>

seed_jane_street() {
  local drive round session clashes ods what
  drive=$(new_drive "Jane Street" 09:00 17:00) && round=$(new_round "$drive" OA) \
    && session=$(new_session "$round" 09:30 11:30 C-301) || { bad "Jane Street drive not created (see log)"; return; }
  within 60 is "http://localhost:8084/sessions/$session/attendance-sheet" .status SCHEDULED \
    || { bad "checkin-service never received the Jane Street session"; return; }
  ok "Jane Street drive, $TODAY 09:30-11:30, C-301"

  upload timetable Quorum_Demo_Timetable.xlsx "semester=$SEMESTER" || { bad "timetable upload failed (see log)"; return; }
  within 60 is http://localhost:8083/timetable/semesters length 1 || { bad "timetable-service never received the timetable"; return; }
  upload shortlist Quorum_Demo_Shortlist.xlsx "roundId=$round" || { bad "shortlist upload failed (see log)"; return; }
  within 60 is "http://localhost:8084/rounds/$round/roster" length 18 || { bad "checkin-service never received the shortlist"; return; }
  upload attendance Quorum_Demo_Attendance.xlsx "sessionId=$session" || { bad "attendance upload failed (see log)"; return; }
  ok "timetable, shortlist and attendance uploaded"

  local clash_url="http://localhost:8083/clashes?roundId=$round&date=$TODAY" clash_count='[.[].clashes[]] | length'
  local od_url="http://localhost:8082/od?date=$TODAY" od_count='[.[] | select(.status == "GRANTED")] | length'
  within 60 is "$clash_url" "$clash_count" $EXPECT_CLASHES
  within 60 is "$od_url" "$od_count" $EXPECT_ODS
  clashes=$(count "$clash_url" "$clash_count")
  ods=$(count "$od_url" "$od_count")
  what="${clashes:-no} clashes, ${ods:-no} ODs (expected $EXPECT_CLASHES and $EXPECT_ODS)"
  if [ "$clashes" = $EXPECT_CLASHES ] && [ "$ods" = $EXPECT_ODS ]; then
    ok "$what"
  else
    case $(date -d "$TODAY" +%u) in 1 | 2) ;; *) what="$what: the demo timetable has classes on Monday and Tuesday only" ;; esac
    bad "$what"
  fi
}

seed_live() {
  local drive round session start end
  start=$(date +%H:%M)
  end=$(date -d '+3 hours' +%H:%M)
  # A session may not cross midnight
  [ "$(date -d '+3 hours' +%F)" = "$TODAY" ] || end=23:59:59
  drive=$(new_drive "Live demo" "$start" "$end") && round=$(new_round "$drive" "Live tap") \
    && session=$(new_session "$round" "$start" "$end" $LIVE_ROOM) || { bad "Live demo drive not created (see log)"; return; }
  within 60 is "http://localhost:8084/sessions/$session/attendance-sheet" .counts.present 0 \
    || { bad "checkin-service never received the Live demo session"; return; }
  LIVE="http://localhost:5173/sessions/$session/attendance"
  ok "Live demo session, $start-$end, $LIVE_ROOM, nobody marked yet"
}

seed() {
  step "5. Demo data"
  if [ $SEED = no ]; then info "skipped (--no-seed)"; return; fi
  TODAY=$(date +%F)
  seed_jane_street
  seed_live
}

# ---------- 6. phone ----------

later() { info "Later: plug the phone in, unlock it, run $READER/run.sh${LIVE:+, then in the app choose Settings, room $LIVE_ROOM, Save}"; }

reader() {
  step "6. Reader, cards and phone"
  local code
  printf -- '--- run.sh\n' >>"$LOG"
  quiet timeout 300 "$READER/run.sh"
  code=$?
  if [ $code != 0 ]; then
    bad "phone reader: $(tail -1 "$LOG" | sed 's/^run.sh: //')"
    later
    return
  fi
  ok "reader registered, cards enrolled, app open"
  [ -n "$LIVE" ] || return
  # run.sh sets the phone up for C-301; the live session is in C-302
  if live_room; then ok "phone set to $LIVE_ROOM for the live tap"; else bad "phone not set to $LIVE_ROOM"; later; fi
}

# Registers the C-302 reader and gives the app its key. The key is never printed or logged.
live_room() {
  local key old new
  key=$(curl -fsS -m 10 -H 'X-User-Id: start-sh' -H 'X-User-Role: DIRECTOR' -H 'Content-Type: application/json' \
    http://localhost:8084/devices -d "{\"deviceId\":\"$LIVE_DEVICE\",\"room\":\"$LIVE_ROOM\"}" 2>>"$LOG" | jq -er .apiKey) || return 1
  old=$(adb shell "run-as $APP cat shared_prefs/reader.xml" 2>/dev/null </dev/null) || return 1
  new=$(printf '%s' "$old" | KEY=$key python3 -c '
import os, sys, xml.etree.ElementTree as E
root = E.fromstring(sys.stdin.read())
for name, value in (("key." + sys.argv[1], os.environ["KEY"]), ("room", sys.argv[2])):
    node = next((s for s in root.findall("string") if s.get("name") == name), None)
    if node is None:
        node = E.SubElement(root, "string", name=name)
    node.text = value
print(E.tostring(root, encoding="unicode"))' $LIVE_DEVICE $LIVE_ROOM 2>>"$LOG") || return 1
  quiet adb shell am force-stop $APP
  printf '%s\n' "$new" | adb shell "run-as $APP sh -c 'cat > shared_prefs/reader.xml'" || return 1
  quiet adb shell am start -n $APP/.MainActivity || return 1
  # 400 = the key is accepted (the UID is not): a check that records no tap
  [ "$(curl -s -o /dev/null -w '%{http_code}' -X POST http://localhost:8084/checkins/tap -H "X-Device-Key: $key" \
    -H 'Content-Type: application/json' -d '{"cardUid":"key-check"}')" = 400 ]
}

# ---------- 7. summary ----------

finish() {
  local down failed deadline=$((SECONDS + 60))
  # run.sh's `docker compose up` runs the one-shot kafka-init again: give it time to finish
  while down=$(not_ready); [ -n "$down" ] && [ $SECONDS -lt $deadline ]; do sleep 2; done
  [ -z "$down" ] || stop "core service down: ${down//$'\n'/; }" "docker compose logs <service>, then ./start.sh again"
  ok "core services still up"
  failed=$(printf '%s\n' "${RESULTS[@]}" | grep -c '^✗')
  if [ "$failed" = 0 ]; then failed="READY"; else failed="RUNNING, but $failed check(s) failed"; fi
  if [ -n "$LIVE" ]; then
    summary "$failed" "open $LIVE" "tap your card on the phone: first tap MARKED, second ALREADY MARKED" \
      "then show Jane Street: Drives, Clashes, OD records"
  else
    summary "$failed" "open http://localhost:5173 and upload the timetable"
  fi
}

main() {
  cd "$ROOT" || exit 1
  mkdir -p logs
  LOG=$ROOT/logs/start-$(date +%Y%m%d-%H%M%S).log
  local arg
  for arg in "$@"; do
    case $arg in
      --rebuild) REBUILD=yes ;;
      --no-seed) SEED=no ;;
      *) echo "usage: ./start.sh [--rebuild] [--no-seed]" >&2; exit 2 ;;
    esac
  done
  export TZ=Asia/Kolkata # the services' time zone: "today" and "now" must mean the same to them
  preflight
  stop_everything
  if [ $REBUILD = yes ]; then rebuild; fi
  start_core
  seed
  reader
  finish
}

# The whole file is read before it runs, so a pull that changes it is harmless
main "$@"
exit 0
