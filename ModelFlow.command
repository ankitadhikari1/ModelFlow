#!/bin/bash
# ModelFlow launcher for macOS and Linux (Windows: use ModelFlow.cmd).
# Starts Ollama and the Laya service if they are not running, builds the Spring Boot app,
# and runs the chat in this Terminal window. Services we started are stopped when you exit.
# On macOS double-click it in Finder; on Linux run: ./ModelFlow.command (or bash ModelFlow.command)
#
# Options (environment variables):
#   NO_COLOR=1         plain output, no colours or animation
#   CLEAR_ON_LAUNCH=0  keep the startup log on screen when the chat opens
#   FORCE_BUILD=1      always rebuild the JAR even if sources have not changed
#   CHATBOT_HOME=...   use a different project folder

if [ -n "${CHATBOT_HOME:-}" ]; then
  PROJECT="$CHATBOT_HOME"
else
  PROJECT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)" || exit 1
fi
# Running from the repository keeps chats, memory and .env in the project folder (the installed
# `modelflow` command uses ~/.modelflow instead).
export MODELFLOW_HOME="${MODELFLOW_HOME:-$PROJECT}"
LAYA_PORT=8001
MODEL="qwen3.5:4b"
LOG_DIR="$PROJECT/logs"
JAR="$PROJECT/target/modelflow-0.0.1-SNAPSHOT.jar"
CLEAR_ON_LAUNCH="${CLEAR_ON_LAUNCH:-1}"

export PATH="/usr/local/bin:/opt/homebrew/bin:$PATH"
OLLAMA_BIN="$(command -v ollama || true)"
[ -x "$OLLAMA_BIN" ] || OLLAMA_BIN="/usr/local/bin/ollama"

STARTED_OLLAMA_PID=""
STARTED_LAYA_PID=""
CHILD_PID=""
RUN_DIR=""
FAILED=0

# ------------------------------------------------------------------
# Styling (disabled automatically when output is not a terminal)
# ------------------------------------------------------------------

if [ -t 1 ] && [ -z "${NO_COLOR+x}" ] && [ "${TERM:-}" != "dumb" ]; then
  FANCY=1
  RESET=$'\033[0m'; BOLD=$'\033[1m'; DIM=$'\033[2m'
  RED=$'\033[31m'; GREEN=$'\033[32m'; YELLOW=$'\033[33m'
  CLEAR_LINE=$'\r\033[2K'; HIDE_CURSOR=$'\033[?25l'; SHOW_CURSOR=$'\033[?25h'
else
  FANCY=0
  RESET=""; BOLD=""; DIM=""; RED=""; GREEN=""; YELLOW=""
  CLEAR_LINE=""; HIDE_CURSOR=""; SHOW_CURSOR=""
fi

FRAMES=(⠋ ⠙ ⠹ ⠸ ⠼ ⠴ ⠦ ⠧ ⠇ ⠏)
FLOW_COLORS=(30 31 32 67 68 69 105 104 98 134 99 69 68 31)

flow_color() { # <palette position>
  [ "$FANCY" = 1 ] || return 0
  local phase=$1 count=${#FLOW_COLORS[@]} index
  index=$(( (phase % count + count) % count ))
  printf '\033[38;5;%sm' "${FLOW_COLORS[$index]}"
}

flow_text() { # <label> <palette phase>
  local label=$1 phase=$2 i
  for ((i = 0; i < ${#label}; i += 2)); do
    flow_color "$((phase + i / 2))"
    printf '%s' "${label:i:2}"
  done
  printf '%s' "$RESET"
}

print_header() {
  local logo="$PROJECT/src/main/resources/terminal-logo.txt"
  local columns=80 row=0 left center right
  if [ -t 1 ]; then
    columns="$(tput cols 2>/dev/null)" || columns=80
  fi

  printf '\n'
  if [ -r "$logo" ] && [ "$columns" -ge 36 ]; then
    while IFS='|' read -r left center right; do
      printf '  %s%s%s%s%s%s%s' \
        "$(flow_color "$row")" "$left" "$(flow_color "$((5 + row))")" "$center" \
        "$(flow_color "$((9 + row))")" "$right" "$RESET"
      case "$row" in
        1) printf '    %s' "$BOLD"; flow_text 'ModelFlow' 2 ;;
        2) printf '    %sLocal & cloud AI%s' "$DIM" "$RESET" ;;
      esac
      printf '\n'
      row=$((row + 1))
    done < "$logo"
  else
    printf '  %s' "$BOLD"
    flow_text 'ModelFlow' 2
    printf '\n'
  fi
  printf '\n'
}

hide_cursor() { printf '%s' "$HIDE_CURSOR"; }
show_cursor() { printf '%s' "$SHOW_CURSOR"; }

# step_line <symbol colour> <symbol> <name> <detail style> <detail>
step_line() {
  printf '%s  %s%s%s  %s%-9s%s %s%s%s\n' "$CLEAR_LINE" "$1" "$2" "$RESET" "$BOLD" "$3" "$RESET" "$4" "$5" "$RESET"
}
step_ok()   { step_line "$GREEN"  "✓" "$1" "$DIM" "$2"; }
step_warn() { step_line "$YELLOW" "!" "$1" ""     "$2"; }
step_fail() { step_line "$RED"    "✗" "$1" "$RED"  "$2"; }

hint() { printf '     %s%s%s\n' "$DIM" "$1" "$RESET"; }

show_log_tail() { # <logfile>
  [ -s "$1" ] || return 0
  printf '\n     %sLast lines of %s:%s\n' "$DIM" "${1##*/}" "$RESET"
  tail -n 6 "$1" | while IFS= read -r line; do
    printf '       %s│ %s%s\n' "$DIM" "$line" "$RESET"
  done
}

# Spinner helpers: animated on a terminal, a single static line otherwise.
start_note() { # <name> <label>
  [ "$FANCY" = 1 ] || printf '  ·  %s  %s...\n' "$1" "$2"
}

draw_spinner() { # <name> <label> <elapsed seconds> <frame>
  [ "$FANCY" = 1 ] || return 0
  local frame=$4 icon
  icon=${FRAMES[$((frame % ${#FRAMES[@]}))]}
  printf '%s  %s%s%s  %s%-9s%s ' \
    "$CLEAR_LINE" "$(flow_color "$((-frame))")" "$icon" "$RESET" "$BOLD" "$1" "$RESET"
  flow_text "$2 (${3}s)" "$((1 - frame))"
}

# ------------------------------------------------------------------
# Lifecycle
# ------------------------------------------------------------------

cleanup() {
  show_cursor
  [ -n "$CHILD_PID" ] && kill "$CHILD_PID" 2>/dev/null
  if [ -n "$RUN_DIR" ]; then
    rm -f -- "$RUN_DIR/${JAR##*/}"
    rmdir -- "$RUN_DIR"
  fi

  if [ "$FAILED" != 1 ] && { [ -n "$STARTED_LAYA_PID" ] || [ -n "$STARTED_OLLAMA_PID" ]; }; then
    echo
    printf '  %sStopping services started by this launcher%s\n' "$DIM" "$RESET"
  fi
  if [ -n "$STARTED_LAYA_PID" ]; then
    kill "$STARTED_LAYA_PID" 2>/dev/null
    [ "$FAILED" = 1 ] || step_ok "Laya" "stopped"
  fi
  if [ -n "$STARTED_OLLAMA_PID" ]; then
    kill "$STARTED_OLLAMA_PID" 2>/dev/null
    [ "$FAILED" = 1 ] || step_ok "Ollama" "stopped"
  fi

  [ "$FAILED" = 1 ] || printf '\n  %sGoodbye!%s\n\n' "$BOLD" "$RESET"
}
trap cleanup EXIT

pause_and_exit() {
  FAILED=1
  show_cursor
  echo
  printf '  %sPress any key to close this window...%s' "$DIM" "$RESET"
  read -n 1 -s -r
  echo
  exit 1
}

# wait_for <url> <name> <label> <timeout seconds> [pid to watch]
# Returns 0 once the URL answers, 1 on timeout or if the watched process dies.
wait_for() {
  local url=$1 name=$2 label=$3 limit=$4 pid=${5:-} start=$SECONDS tick=0
  start_note "$name" "$label"
  while [ $((SECONDS - start)) -lt "$limit" ]; do
    if [ $((tick % 10)) -eq 0 ]; then
      curl -s -m 2 "$url" >/dev/null 2>&1 && return 0
      if [ -n "$pid" ] && ! kill -0 "$pid" 2>/dev/null; then
        return 1
      fi
    fi
    draw_spinner "$name" "$label" "$((SECONDS - start))" "$tick"
    tick=$((tick + 1))
    sleep 0.1
  done
  return 1
}

# run_task <name> <label> <logfile> <command...>
# Runs the command in the background with a spinner and returns its exit status.
run_task() {
  local name=$1 label=$2 log=$3 start=$SECONDS tick=0 rc
  shift 3
  start_note "$name" "$label"
  "$@" >> "$log" 2>&1 &
  CHILD_PID=$!
  while kill -0 "$CHILD_PID" 2>/dev/null; do
    draw_spinner "$name" "$label" "$((SECONDS - start))" "$tick"
    tick=$((tick + 1))
    sleep 0.1
  done
  wait "$CHILD_PID"
  rc=$?
  CHILD_PID=""
  return $rc
}

build_app() (
  cd "$PROJECT" || return 1
  mkdir -p "$PROJECT/target" || return 1
  build_dir="$(mktemp -d "$PROJECT/target/launcher-build.XXXXXXXX")" || return 1
  trap 'rm -rf -- "$build_dir"' EXIT
  ./mvnw -q -DskipTests "-Dmodelflow.build.directory=$build_dir" package || return 1
  mv -f -- "$build_dir/${JAR##*/}" "$JAR"
)

# ------------------------------------------------------------------
# Start
# ------------------------------------------------------------------

[ "$FANCY" = 1 ] && clear
print_header
hide_cursor
printf '  %sStarting services%s\n\n' "$BOLD" "$RESET"

if [ ! -d "$PROJECT" ]; then
  step_fail "Project" "folder not found"
  hint "$PROJECT"
  hint "Set CHATBOT_HOME to the ModelFlow project folder."
  pause_and_exit
fi
mkdir -p "$LOG_DIR"

# 1. Ollama (local model runtime)
OLLAMA_URL="http://localhost:11434/api/tags"
if curl -s -m 2 "$OLLAMA_URL" >/dev/null 2>&1; then
  step_ok "Ollama" "local model runtime · already running"
else
  if [ ! -x "$OLLAMA_BIN" ]; then
    step_fail "Ollama" "not installed"
    hint "Get it from https://ollama.com (Linux: curl -fsSL https://ollama.com/install.sh | sh)"
    pause_and_exit
  fi
  t0=$SECONDS
  "$OLLAMA_BIN" serve > "$LOG_DIR/ollama.log" 2>&1 &
  STARTED_OLLAMA_PID=$!
  if wait_for "$OLLAMA_URL" "Ollama" "starting local model runtime" 30 "$STARTED_OLLAMA_PID"; then
    step_ok "Ollama" "local model runtime · started ($((SECONDS - t0))s)"
  else
    step_fail "Ollama" "did not start"
    hint "Check the logs in $LOG_DIR"
    show_log_tail "$LOG_DIR/ollama.log"
    pause_and_exit
  fi
fi

# 2. Local model
if "$OLLAMA_BIN" list 2>/dev/null | grep -q "$MODEL"; then
  step_ok "Model" "$MODEL · ready"
else
  t0=$SECONDS
  if run_task "Model" "downloading $MODEL (first run only)" "$LOG_DIR/ollama.log" "$OLLAMA_BIN" pull "$MODEL"; then
    step_ok "Model" "$MODEL · downloaded ($((SECONDS - t0))s)"
  else
    step_warn "Model" "could not download $MODEL, the local model may be unavailable"
    hint "See $LOG_DIR/ollama.log"
  fi
fi

# 3. Laya (routing service)
LAYA_HEALTH="http://localhost:$LAYA_PORT/health"
if curl -s -m 2 "$LAYA_HEALTH" 2>/dev/null | grep -q '"UP"'; then
  step_ok "Laya" "routing service · already running"
else
  if [ ! -x "$PROJECT/laya-service/venv/bin/python" ]; then
    step_fail "Laya" "virtual environment not found"
    hint "Create it: python3 -m venv laya-service/venv && laya-service/venv/bin/python -m pip install -r laya-service/requirements.txt"
    pause_and_exit
  fi
  t0=$SECONDS
  # Run uvicorn with the venv's Python. exec replaces the subshell so $! is the uvicorn process itself.
  (cd "$PROJECT/laya-service" && exec ./venv/bin/python -m uvicorn app:app --host 127.0.0.1 --port "$LAYA_PORT") \
    > "$LOG_DIR/laya.log" 2>&1 &
  STARTED_LAYA_PID=$!
  if wait_for "$LAYA_HEALTH" "Laya" "starting routing service" 60 "$STARTED_LAYA_PID"; then
    step_ok "Laya" "routing service · started ($((SECONDS - t0))s)"
  else
    step_fail "Laya" "did not start"
    hint "Check the logs in $LOG_DIR"
    show_log_tail "$LOG_DIR/laya.log"
    pause_and_exit
  fi
fi

# 4. Spring Boot chatbot (build if needed, then run here)
if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then
  JAVA_HOME="$(/usr/libexec/java_home 2>/dev/null || true)"
  [ -n "$JAVA_HOME" ] && export JAVA_HOME
fi
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if ! command -v "$JAVA_BIN" >/dev/null 2>&1; then
  step_fail "ModelFlow" "Java not found"
  hint "Install JDK 21 or later (https://adoptium.net) and try again."
  pause_and_exit
fi

needs_build() {
  [ "${FORCE_BUILD:-0}" = "1" ] && return 0
  [ ! -f "$JAR" ] && return 0
  [ "$PROJECT/pom.xml" -nt "$JAR" ] && return 0
  [ -n "$(find "$PROJECT/src" -type f -newer "$JAR" -print -quit 2>/dev/null)" ] && return 0
  return 1
}

if needs_build; then
  : > "$LOG_DIR/build.log"
  t0=$SECONDS
  if run_task "ModelFlow" "building application" "$LOG_DIR/build.log" build_app && [ -f "$JAR" ]; then
    step_ok "ModelFlow" "application · built ($((SECONDS - t0))s)"
  else
    step_fail "ModelFlow" "build failed"
    hint "See $LOG_DIR/build.log"
    show_log_tail "$LOG_DIR/build.log"
    pause_and_exit
  fi
else
  step_ok "ModelFlow" "application · up to date"
fi

# Keep each running JVM on its own archive, even if another launcher rebuilds the main JAR.
RUN_DIR="$(mktemp -d "${TMPDIR:-/tmp}/modelflow-run.XXXXXXXX")" || pause_and_exit
RUN_JAR="$RUN_DIR/${JAR##*/}"
if ! cp -- "$JAR" "$RUN_JAR" || [ ! -s "$RUN_JAR" ] \
    || { command -v unzip >/dev/null 2>&1 && ! unzip -tq "$RUN_JAR" >/dev/null 2>&1; }; then
  step_fail "ModelFlow" "could not prepare the application JAR"
  hint "Rebuild the application with FORCE_BUILD=1"
  pause_and_exit
fi

echo
printf '  %s✓%s  %sAll systems ready%s\n' "$GREEN" "$RESET" "$BOLD" "$RESET"

cd "$PROJECT" || pause_and_exit
show_cursor

if [ "$FANCY" = 1 ] && [ "$CLEAR_ON_LAUNCH" = 1 ]; then
  sleep 1
  clear
else
  echo
fi

"$JAVA_BIN" --enable-native-access=ALL-UNNAMED -jar "$RUN_JAR"
