#!/usr/bin/env bash
set -euo pipefail

BROKERS="${REDPANDA_BROKERS:-redpanda:9092}"
PARTITIONS="${REDPANDA_DEFAULT_PARTITIONS:-3}"
REPLICATION="${REDPANDA_DEFAULT_REPLICATION:-1}"

create_topic() {
  local name="$1"
  shift
  if rpk topic describe "$name" -X "brokers=$BROKERS" >/dev/null 2>&1; then
    echo "Topic '$name' already exists, skipping."
  else
    echo "Creating topic '$name'..."
    rpk topic create "$name" \
      -X "brokers=$BROKERS" \
      --partitions "$PARTITIONS" \
      --replicas "$REPLICATION" \
      "$@"
  fi
}

create_topic "visitor.new-pages" -c "cleanup.policy=delete" -c "retention.ms=3600000"
create_topic "visitor.parsed-data" -c "cleanup.policy=delete" -c "retention.ms=3600000"
create_topic "visitor.exec" -c "cleanup.policy=delete" -c "retention.ms=86400000"
create_topic "visitor.strategy-updates" -c "cleanup.policy=compact"
create_topic "visitor.graph-updates" -c "cleanup.policy=compact"
create_topic "visitor.dlq" -c "cleanup.policy=delete" -c "retention.ms=604800000"

echo "All Redpanda topics provisioned."
