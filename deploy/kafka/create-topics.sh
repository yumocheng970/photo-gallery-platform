#!/bin/bash
# Creates every application topic and its dead-letter topic. Idempotent (--if-not-exists).
# 3 partitions each (spec §5). Replication factor 1: local/demo clusters have a single broker.
# A DLT must have at least as many partitions as its source topic (records keep their partition number).
# Usage: create-topics.sh <bootstrap-server>
set -euo pipefail
BOOTSTRAP="${1:?usage: create-topics.sh <bootstrap-server>}"
KT=/opt/kafka/bin/kafka-topics.sh

for topic in photo.processed photo.rejected album.ready; do
  for t in "$topic" "$topic.DLT"; do
    "$KT" --bootstrap-server "$BOOTSTRAP" --create --if-not-exists --topic "$t" --partitions 3 --replication-factor 1
  done
done
"$KT" --bootstrap-server "$BOOTSTRAP" --list
