#!/usr/bin/env bash
# Build and install the newest plugin distribution into the running IntelliJ IDEA.
set -euo pipefail

PROJECT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
DISTRIBUTIONS_DIR="$PROJECT_DIR/build/distributions"
MCP_URL="${INTELLIJ_MCP_URL:-http://127.0.0.1:29170/index-mcp/streamable-http}"

cd "$PROJECT_DIR"

echo "Building plugin..."
./gradlew buildPlugin

shopt -s nullglob
archives=("$DISTRIBUTIONS_DIR"/*.zip)
shopt -u nullglob

if ((${#archives[@]} == 0)); then
    echo "Error: no plugin ZIP found in $DISTRIBUTIONS_DIR" >&2
    exit 1
fi

latest="${archives[0]}"
latest_mtime=$(stat -f '%m' "$latest")
for archive in "${archives[@]:1}"; do
    mtime=$(stat -f '%m' "$archive")
    if ((mtime > latest_mtime)); then
        latest="$archive"
        latest_mtime=$mtime
    fi
done

echo "Installing: $latest"
response=$(curl --fail-with-body --silent --show-error --max-time 60 \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    --data-binary @- <<JSON
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_install_plugin","arguments":{"path":"$latest","project_path":"$PROJECT_DIR"}}}
JSON
)

printf '%s\n' "$response"

if ! printf '%s' "$response" | python3 -c '
import json
import sys

try:
    payload = json.load(sys.stdin)
except json.JSONDecodeError as exc:
    print(f"Error: MCP returned invalid JSON: {exc}", file=sys.stderr)
    raise SystemExit(1)

if payload.get("error") or payload.get("result", {}).get("isError") is True:
    raise SystemExit(1)
' ; then
    echo "Error: IntelliJ MCP installation failed." >&2
    exit 1
fi

echo "Plugin installed. Restarting IntelliJ..."
restart_status=0
restart_response=$(curl --fail-with-body --silent --show-error --max-time 60 \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    --data-binary @- <<JSON
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"ide_restart","arguments":{"project_path":"$PROJECT_DIR"}}}
JSON
) || restart_status=$?

if [[ -n "$restart_response" ]]; then
    printf '%s\n' "$restart_response"
    if ! printf '%s' "$restart_response" | python3 -c '
import json
import sys

try:
    payload = json.load(sys.stdin)
except json.JSONDecodeError as exc:
    print(f"Error: MCP returned invalid restart response: {exc}", file=sys.stderr)
    raise SystemExit(1)

if payload.get("error") or payload.get("result", {}).get("isError") is True:
    raise SystemExit(1)
' ; then
        echo "Error: IntelliJ MCP restart failed." >&2
        exit 1
    fi
elif ((restart_status != 0)); then
    # ide_restart terminates the MCP server, so curl can report a disconnect even
    # though the restart was successfully initiated.
    echo "MCP connection closed while IntelliJ restarted."
fi

echo "IntelliJ restart requested."
