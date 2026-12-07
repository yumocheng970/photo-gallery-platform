#!/usr/bin/env bash
# Processes one uploaded original in kind by running image-lambda's real handler (LocalRunner, a plain JVM) as a
# Kubernetes Job inside the cluster, where it reaches LocalStack and Kafka by their Service names.
# This stands in for the S3 ObjectCreated -> AWS Lambda trigger. It is NOT AWS Lambda (no Lambda runtime, IAM, VPC
# networking or async retry policy).
#
# Usage: scripts/kind-process.sh <originalKey>
# Exit code: 0 = handler finished (processed or permanently rejected), 1 = transient failure / Job failed.
set -euo pipefail

KEY="${1:?usage: kind-process.sh <originalKey>}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NS=photo-gallery
KCTX=kind-photo-gallery
k() { kubectl --context "$KCTX" -n "$NS" "$@"; }

[[ "$KEY" =~ ^[A-Za-z0-9/._-]+$ ]] || { echo "unsupported characters in key: $KEY" >&2; exit 2; }
TAG="$(cat "$ROOT/deploy/k8s/kind/.generated/image-tag" 2>/dev/null)" \
  || { echo "no deployed image tag; run scripts/kind-up.sh first" >&2; exit 2; }
CONFIG="$(k get deployment gallery-service -o jsonpath='{.spec.template.spec.containers[0].envFrom[0].configMapRef.name}')"
JOB="image-lambda-$(date +%s)-$RANDOM"

# Strimzi rehearsal (deploy/k8s/kind-strimzi): connect like the AWS Lambda will, from outside the Kafka Pod network
# path: node InternalIP + external NodePort listener, SASL_SSL (SCRAM-SHA-512), Strimzi cluster CA as trust store,
# hostname verification on. Plain-Kafka kind setup: the in-cluster bootstrap from app-config.
SECURE_ENV=""
if k get kafka photo-kafka >/dev/null 2>&1; then
  NODE_IP="$(k get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')"
  SECURE_ENV="
            - {name: KAFKA_BOOTSTRAP_SERVERS, value: \"$NODE_IP:32100\"}
            - {name: KAFKA_SECURITY_PROTOCOL, value: SASL_SSL}
            - {name: KAFKA_SASL_USERNAME, value: image-lambda}
            - name: KAFKA_SASL_PASSWORD
              valueFrom: {secretKeyRef: {name: image-lambda, key: password}}
            - name: KAFKA_SSL_TRUSTSTORE_PEM
              valueFrom: {secretKeyRef: {name: photo-kafka-cluster-ca-cert, key: ca.crt}}"
  echo "kind-process: Strimzi mode, bootstrap $NODE_IP:32100 (SASL_SSL)" >&2
fi

k apply -f - >/dev/null <<EOF
apiVersion: batch/v1
kind: Job
metadata:
  name: $JOB
  labels: {app.kubernetes.io/name: image-lambda, app.kubernetes.io/part-of: photo-gallery}
spec:
  backoffLimit: 0                 # one invocation; the caller decides whether to retry
  ttlSecondsAfterFinished: 600
  template:
    metadata:
      labels: {app.kubernetes.io/name: image-lambda}
    spec:
      enableServiceLinks: false
      restartPolicy: Never
      securityContext: {runAsNonRoot: true, runAsUser: 10001, seccompProfile: {type: RuntimeDefault}}
      containers:
        - name: image-lambda
          image: photo-gallery/image-lambda:$TAG
          imagePullPolicy: IfNotPresent
          args: ["--key", "$KEY"]
          envFrom:
            - configMapRef: {name: $CONFIG}
          env:
            - {name: KIND_PROCESS, value: "1"}$SECURE_ENV
          resources:
            requests: {cpu: 250m, memory: 384Mi}
            limits: {memory: 768Mi}
          securityContext: {allowPrivilegeEscalation: false, capabilities: {drop: [ALL]}}
EOF

status=""
for _ in $(seq 1 120); do
  succeeded="$(k get job "$JOB" -o jsonpath='{.status.succeeded}')"
  failed="$(k get job "$JOB" -o jsonpath='{.status.failed}')"
  if [[ "${succeeded:-0}" -ge 1 ]]; then status=ok; break; fi
  if [[ "${failed:-0}" -ge 1 ]]; then status=failed; break; fi
  sleep 1
done
k logs "job/$JOB" 2>/dev/null || true
case "$status" in
  ok) exit 0 ;;
  failed) echo "kind-process: Job $JOB failed" >&2; exit 1 ;;
  *) echo "kind-process: Job $JOB did not finish in 120s" >&2; exit 1 ;;
esac
