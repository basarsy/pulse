#!/usr/bin/env bash
# Applies the full manifests to a real cluster and checks that every workload starts. Rendering
# them can't catch a pod that crashes. Needs the two images loaded into the cluster and
# k8s/config/secrets.env. Run from the repository root: bash k8s/tests/deploy.sh
set -euo pipefail

NS=pulse

diagnose() {
  kubectl -n "$NS" get pods -o wide
  kubectl -n "$NS" get events --sort-by=.lastTimestamp | tail -20
  for c in pulse-app kafka postgres redis grafana prometheus dashboard; do
    echo "--- $c"
    kubectl -n "$NS" logs -l "component=$c" --all-containers --tail=30 || true
  done
}
trap 'status=$?; [[ $status == 0 ]] || diagnose; exit $status' EXIT

kubectl apply -k k8s
for workload in statefulset/postgres statefulset/kafka deployment/redis deployment/pulse-app \
                deployment/dashboard deployment/grafana deployment/prometheus; do
  kubectl -n "$NS" rollout status "$workload" --timeout=180s
done

# Kafka has no readiness probe, so ask it. The app creates these topics once it reaches Kafka.
echo "--- the app reached Kafka"
for attempt in $(seq 12); do
  topics=$(MSYS_NO_PATHCONV=1 kubectl -n "$NS" exec kafka-0 -c kafka -- env KAFKA_HEAP_OPTS=-Xmx128m \
    /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list || true)
  [[ $topics == *vehicle.commands* ]] && break
  sleep 5
done
[[ $topics == *vehicle.commands* ]] || { echo "FAIL: the app's topics are missing in Kafka" >&2; exit 1; }

echo "OK: every workload started"
