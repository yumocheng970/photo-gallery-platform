#!/usr/bin/env bash
# Builds the four container images from jars Maven already built, tagged photo-gallery/<module>:<tag>.
# Usage: scripts/build-images.sh [tag]      (default tag: git short SHA, plus "-dirty" if the tree has changes)
# Needs: ./mvnw -B -DskipTests package   (or mvn verify) first.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
if [[ $# -ge 1 ]]; then
  TAG="$1"
else
  TAG="$(git rev-parse --short HEAD)"
  if [[ -n "$(git status --porcelain)" ]]; then TAG="$TAG-dirty"; fi
fi

for module in gallery-service gateway notification-worker image-lambda; do
  jar="$module/target/$module-0.1.0-SNAPSHOT.jar"
  [[ -f "$jar" ]] || { echo "Missing $jar. Run ./mvnw -B -DskipTests package first." >&2; exit 2; }
done

for module in gallery-service gateway notification-worker; do
  docker build -q -f deploy/docker/Dockerfile --build-arg MODULE="$module" -t "photo-gallery/$module:$TAG" . >/dev/null
  echo "built photo-gallery/$module:$TAG"
done
docker build -q -f deploy/docker/image-lambda.Dockerfile -t "photo-gallery/image-lambda:$TAG" . >/dev/null
echo "built photo-gallery/image-lambda:$TAG"
echo "$TAG"
