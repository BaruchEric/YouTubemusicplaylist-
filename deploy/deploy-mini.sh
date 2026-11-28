#!/usr/bin/env bash
# Deploys the Kotlin Multiplatform server (:server) and Kotlin/Wasm web client (:composeApp)
# from main to macmini-2018, where cratesync.service serves https://music.beric.ca on
# 127.0.0.1:4420 behind the beric-mini tunnel and beric.ca edge gate.
#
# Usage: deploy/deploy-mini.sh [--built]
#        MINI_HOST=macmini-ts deploy/deploy-mini.sh
set -euo pipefail
cd "$(dirname "$0")/.."

DEST=/opt/stacks/cratesync
PORT=4420
UNIT=cratesync.service

BUILD_MODE="build"
case "${1:-}" in
    "") ;;
    --built) BUILD_MODE="built" ;;
    *) echo "Usage: $0 [--built]" >&2; exit 2 ;;
esac

if [ -n "$(git status --porcelain)" ]; then
    echo "The working tree has uncommitted changes. Commit them first so what runs is always a commit." >&2
    exit 1
fi
REV=$(git rev-parse --short HEAD)

if [ "$BUILD_MODE" = "build" ]; then
    ./gradlew :server:shadowJar :composeApp:wasmJsBrowserDistribution
fi

JAR=server/build/libs/server-all.jar
DIST=composeApp/build/dist/wasmJs/productionExecutable

test -s "$JAR"
for file in index.html cratesyncWeb.js firebase-applet-config.json; do
    test -s "$DIST/$file"
done
compgen -G "$DIST/*.wasm" > /dev/null

HOST=""
for candidate in ${MINI_HOST:-macmini-ip macmini macmini-ts}; do
    if ssh -o ConnectTimeout=4 -o BatchMode=yes "$candidate" true 2>/dev/null; then
        HOST=$candidate
        break
    fi
done
if [ -z "$HOST" ]; then
    echo "macmini-2018 does not answer on any ssh alias." >&2
    exit 1
fi

MANIFEST=$(mktemp)
trap 'rm -f "$MANIFEST"' EXIT
(cd "$DIST" && find . -type f ! -name '*.map' | LC_ALL=C sort | while IFS= read -r asset; do
    shasum -a 256 "$asset"
done) > "$MANIFEST"
RELEASE=$(shasum -a 256 "$MANIFEST" | cut -d' ' -f1)
JAR_SHA=$(shasum -a 256 "$JAR" | cut -d' ' -f1)

echo "Deploying commit $REV (web $RELEASE, server ${JAR_SHA:0:12}) to $HOST:$DEST"

STAGE=$(ssh "$HOST" "mkdir -p $DEST/web/releases $DEST/server/releases && mktemp -d $DEST/stage.XXXXXXXX")
rsync -az --exclude='*.map' "$DIST/" "$HOST:$STAGE/web/"
rsync -az "$MANIFEST" "$HOST:$STAGE/web/SHA256SUMS"
rsync -az "$JAR" "$HOST:$STAGE/server-all.jar"
rsync -az deploy/cratesync.service "$HOST:$STAGE/cratesync.service"
rsync -az firebase-applet-config.json "$HOST:$STAGE/firebase-applet-config.json"

ssh "$HOST" bash -s -- "$DEST" "$STAGE" "$RELEASE" "$JAR_SHA" "$REV" "$PORT" "$UNIT" <<'REMOTE'
set -euo pipefail
DEST=$1 STAGE=$2 RELEASE=$3 JAR_SHA=$4 REV=$5 PORT=$6 UNIT=$7
exec 9>"$DEST/deploy.lock"
flock 9
trap 'rm -rf "$STAGE"' EXIT

(cd "$STAGE/web" && sha256sum --quiet -c SHA256SUMS)
printf '%s  %s\n' "$JAR_SHA" "$STAGE/server-all.jar" | sha256sum --quiet -c -

WEB_TARGET="$DEST/web/releases/$RELEASE"
if [[ ! -d "$WEB_TARGET" ]]; then
    mv "$STAGE/web" "$WEB_TARGET"
fi
SERVER_TARGET="$DEST/server/releases/$JAR_SHA.jar"
if [[ ! -f "$SERVER_TARGET" ]]; then
    mv "$STAGE/server-all.jar" "$SERVER_TARGET"
fi
install -m 644 "$STAGE/firebase-applet-config.json" "$DEST/firebase-applet-config.json"

PREV_WEB=$(readlink "$DEST/web/current" || true)
PREV_SERVER=$(readlink "$DEST/server/current.jar" || true)
PREV_UNIT=""
if [[ -f "/etc/systemd/system/$UNIT" ]]; then
    PREV_UNIT=$(mktemp)
    cp "/etc/systemd/system/$UNIT" "$PREV_UNIT"
fi

switch_link() {
    local target=$1 link=$2
    ln -s "$target" "${link}.tmp.$$"
    mv -Tf "${link}.tmp.$$" "$link"
}

mkdir -p "$DEST/web/legacy-assets"
if [[ -n "$PREV_WEB" && -d "$PREV_WEB" ]]; then
    for asset in "$PREV_WEB"/*.wasm; do
        [[ -f "$asset" ]] || continue
        legacy="$DEST/web/legacy-assets/${asset##*/}"
        if [[ ! -e "$legacy" ]]; then ln "$asset" "$legacy"; fi
    done
fi

switch_link "$WEB_TARGET" "$DEST/web/current"
switch_link "$SERVER_TARGET" "$DEST/server/current.jar"

sudo install -m 644 "$STAGE/cratesync.service" "/etc/systemd/system/$UNIT"
sudo systemctl daemon-reload
sudo systemctl enable "$UNIT" >/dev/null 2>&1
sudo systemctl restart "$UNIT"

verify() {
    local url="http://127.0.0.1:$PORT"
    local healthy=0
    for _ in $(seq 1 25); do
        if curl -fsS "$url/api/health" 2>/dev/null | grep -Fq '"status":"ok"'; then
            healthy=1
            break
        fi
        sleep 1
    done
    [[ "$healthy" -eq 1 ]] || return 1

    curl -fsS "$url/" | grep -Fq "<base href=\"/releases/$RELEASE/\">" || return 1
    for asset in "$WEB_TARGET"/index.html "$WEB_TARGET"/cratesyncWeb.js "$WEB_TARGET"/firebase-applet-config.json "$WEB_TARGET"/*.wasm; do
        cmp -s "$asset" <(curl -fsS "$url/releases/$RELEASE/${asset##*/}") || return 1
    done
    local studio_status
    studio_status=$(curl -sS -o /dev/null -w '%{http_code}' "$url/studio/")
    [[ "$studio_status" == "301" || "$studio_status" == "308" ]] || return 1
}

if ! verify; then
    echo "CrateSync failed origin verification on 127.0.0.1:$PORT. Rolling back..." >&2
    if [[ -n "$PREV_WEB" ]]; then switch_link "$PREV_WEB" "$DEST/web/current"; else rm -f "$DEST/web/current"; fi
    if [[ -n "$PREV_SERVER" ]]; then switch_link "$PREV_SERVER" "$DEST/server/current.jar"; else rm -f "$DEST/server/current.jar"; fi
    if [[ -n "$PREV_UNIT" ]]; then
        sudo install -m 644 "$PREV_UNIT" "/etc/systemd/system/$UNIT"
        sudo systemctl daemon-reload
    fi
    sudo systemctl restart "$UNIT" || true
    sudo journalctl -u "$UNIT" -n 30 --no-pager >&2 || true
    rm -f "$PREV_UNIT"
    exit 1
fi

rm -f "$PREV_UNIT"
printf '%s\n' "$REV" > "$DEST/DEPLOYED"
printf 'cratesync.service is active: commit %s serving Kotlin/Wasm release %s on 127.0.0.1:%s\n' "$REV" "$RELEASE" "$PORT"
REMOTE
