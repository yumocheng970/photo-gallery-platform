#!/usr/bin/env bash
# Deletes the local kind cluster "photo-gallery" and everything in it (including its Postgres/Kafka volumes).
# Keeps deploy/k8s/kind/.generated/secrets.env so a new cluster reuses the same local secrets; delete that file to
# rotate them.
set -euo pipefail
if kind get clusters 2>/dev/null | grep -qx photo-gallery; then
  kind delete cluster --name photo-gallery
else
  echo "no kind cluster named photo-gallery"
fi
