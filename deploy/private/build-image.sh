#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
ROOT_DIR="$PWD"

if [[ -z "${JAVA_HOME:-}" ]]; then
  for path in /usr/lib/jvm/java-21* "$HOME"/tools/jdk-21* "$HOME"/jdks/jdk-21*; do
    if [[ -x "$path/bin/javac" ]]; then export JAVA_HOME="$path"; break; fi
  done
fi
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

TAG="r1"
BUILD_CLIENTS=false
OUT_JSON=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag) TAG="$2"; shift 2 ;;
    --ensure-clients) BUILD_CLIENTS=true; shift ;;
    --out-json) OUT_JSON="$2"; shift 2 ;;
    *) echo "Usage: deploy/private/build-image.sh [--tag r1] [--ensure-clients] [--out-json file.json]" >&2; exit 2 ;;
  esac
done

IMAGE_REF="localhost/qantara-bank-server:$TAG"

./gradlew -q jar
CP=$(./gradlew -q printRuntimeClasspath)

CLIENT_DIRS=(
  clients/web/apps:web
  clients/desktop:desktop
  clients/kiosk:kiosk
  clients/mobile/web-preview:mobile
  clients/oversight:oversight
  clients/controller:controller
)

for spec in "${CLIENT_DIRS[@]}"; do
  pkg="${spec%%:*}"
  if [[ "$BUILD_CLIENTS" == true || ! -d "$ROOT_DIR/$pkg/dist" ]]; then
    pushd "$ROOT_DIR/$pkg" >/dev/null
    if [[ ! -d node_modules ]]; then
      npm ci --ignore-scripts --no-audit --no-fund --prefer-offline
    fi
    npm run build
    popd >/dev/null
  fi
done

STAGE=$(mktemp -d /tmp/qantara-bank-image-XXXXXX)
trap 'rm -rf -- "$STAGE"' EXIT
mkdir -p "$STAGE/bin" "$STAGE/libs" "$STAGE/static/observability" "$STAGE/config"

CGO_ENABLED=0 go build -o "$STAGE/bin/qantara-tlsgateway" "$ROOT_DIR/deploy/private/tlsgateway"

cp "$ROOT_DIR"/build/libs/bank-simulation-*.jar "$STAGE/libs/"
IFS=':' read -r -a CP_ITEMS <<< "$CP"
for item in "${CP_ITEMS[@]}"; do
  if [[ -f "$item" && "$item" == *.jar ]]; then
    cp "$item" "$STAGE/libs/"
  fi
done

for spec in "${CLIENT_DIRS[@]}"; do
  pkg="${spec%%:*}"
  mount_name="${spec##*:}"
  mkdir -p "$STAGE/static/$mount_name"
  cp -a "$ROOT_DIR/$pkg/dist/." "$STAGE/static/$mount_name/"
done
cp -a "$ROOT_DIR/observability/dashboard/." "$STAGE/static/observability/"
cp "$ROOT_DIR/deploy/config/profile.schema.json" "$STAGE/config/"
chmod 0755 "$STAGE"
chmod -R a+rX "$STAGE"

BASE_IMAGE="quay.io/keycloak/keycloak@sha256:9409c59bdfb65dbffa20b11e6f18b8abb9281d480c7ca402f51ed3d5977e6007"
if command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1; then
  PULL_FLAGS=()
  if docker image inspect "$BASE_IMAGE" >/dev/null 2>&1; then
    PULL_FLAGS=(--pull=false)
  fi
  docker build "${PULL_FLAGS[@]}" -f "$ROOT_DIR/deploy/private/Containerfile" -t "$IMAGE_REF" "$STAGE" >/dev/null
  IMG_ID=$(docker image inspect "$IMAGE_REF" --format '{{.Id}}')
  IMG_USER=$(docker image inspect "$IMAGE_REF" --format '{{.Config.User}}')
elif command -v podman >/dev/null 2>&1; then
  podman build --format docker --pull=missing -f "$ROOT_DIR/deploy/private/Containerfile" -t "$IMAGE_REF" "$STAGE" >/dev/null
  IMG_ID=$(podman image inspect "$IMAGE_REF" --format '{{.Id}}')
  IMG_USER=$(podman image inspect "$IMAGE_REF" --format '{{.Config.User}}')
else
  echo "UNAVAILABLE: neither docker nor podman found" >&2
  exit 2
fi

if [[ "$IMG_USER" != "1000" ]]; then
  echo "Image must run as non-root user 1000, found $IMG_USER" >&2
  exit 1
fi

if [[ -n "$OUT_JSON" ]]; then
  python3 - "$IMAGE_REF" "$IMG_ID" "$IMG_USER" "$OUT_JSON" <<'PY'
import json, sys
from pathlib import Path
Path(sys.argv[4]).write_text(json.dumps({
    "imageRef": sys.argv[1],
    "imageId": sys.argv[2],
    "user": sys.argv[3],
    "simulation": True,
}, indent=2) + "\n", encoding="utf-8")
PY
fi

echo "QANTARA_IMAGE_BUILT tag=$IMAGE_REF id=$IMG_ID user=$IMG_USER"
