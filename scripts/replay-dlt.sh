#!/usr/bin/env bash
# Manual DLT replay: copies records from <topic>.DLT back to <topic>, keeping each record's key (albumId), so the
# normal consumer processes them again. Safe because every consumer is idempotent (eventId / per-album dedupe):
# replaying an event that was already applied is a logged no-op.
#
# Fix the cause FIRST (e.g. the database outage that exhausted the retries). Replaying a malformed record only sends
# it back to the DLT.
#
# Usage: scripts/replay-dlt.sh <topic> [max-records]
#   e.g. scripts/replay-dlt.sh photo.processed 100
# The replay position is tracked by consumer group "dlt-replay.<topic>", so each DLT record is replayed once.
# To replay everything again:  kafka-consumer-groups.sh --group dlt-replay.<topic> --reset-offsets --to-earliest
#                              --topic <topic>.DLT --execute
#
# Environment:
#   KAFKA_EXEC       how to run a command where Kafka's CLI tools exist
#                    (default: docker compose -f deploy/compose.yaml exec -T kafka;
#                     kind:    kubectl exec -i -n photo-gallery kafka-0 --)
#   KAFKA_BOOTSTRAP  bootstrap address as seen from there (default kafka:29092; kind: kafka:9092)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TOPIC="${1:?usage: replay-dlt.sh <topic> [max-records]}"
MAX="${2:-100}"
case "$TOPIC" in
  photo.processed|photo.rejected|album.ready) ;;
  *) echo "unknown topic: $TOPIC" >&2; exit 2 ;;
esac
read -r -a EXEC <<< "${KAFKA_EXEC:-docker compose -f $ROOT/deploy/compose.yaml exec -T kafka}"
BOOTSTRAP="${KAFKA_BOOTSTRAP:-kafka:29092}"
BIN=/opt/kafka/bin
TAB=$'\t'

records="$("${EXEC[@]}" "$BIN/kafka-console-consumer.sh" --bootstrap-server "$BOOTSTRAP" \
  --topic "$TOPIC.DLT" --group "dlt-replay.$TOPIC" --from-beginning \
  --max-messages "$MAX" --timeout-ms 10000 \
  --property print.key=true --property key.separator="$TAB" 2>/dev/null || true)"

if [[ -z "$records" ]]; then
  echo "No new records in $TOPIC.DLT for group dlt-replay.$TOPIC"
  exit 0
fi
count=$(printf '%s\n' "$records" | wc -l | tr -d ' ')
printf '%s\n' "$records" | "${EXEC[@]}" "$BIN/kafka-console-producer.sh" --bootstrap-server "$BOOTSTRAP" \
  --topic "$TOPIC" --producer-property acks=all \
  --property parse.key=true --property key.separator="$TAB"
echo "Replayed $count record(s) from $TOPIC.DLT to $TOPIC"
