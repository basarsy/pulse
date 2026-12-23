#!/usr/bin/env bash
# Moves the data of a deployment from before Postgres and Kafka used a subdirectory of their volume
# (postgres: pgdata/, kafka: data/). Stops the workload; `kubectl apply -k k8s` starts it again.
# Safe to run again if it was interrupted. Usage: bash k8s/move-volume-data.sh postgres|kafka
set -euo pipefail

NS=pulse
case "${1:-}" in
  postgres) image=postgres:16-alpine; user=70; claim=postgres-data-postgres-0; dir=pgdata; marker=PG_VERSION ;;
  kafka) image=apache/kafka:3.7.0; user=1000; claim=kafka-data-kafka-0; dir=data; marker=meta.properties ;;
  *) echo "usage: $0 postgres|kafka" >&2; exit 2 ;;
esac
pod="move-$1-data"

kubectl -n "$NS" get pvc "$claim" >/dev/null
kubectl -n "$NS" scale "statefulset/$1" --replicas=0
kubectl -n "$NS" wait --for=delete "pod/$1-0" --timeout=120s

# Runs as the workload's own user: files moved by root would leave a directory it can't use. The
# marker file moves last, so an interrupted move still counts as unmoved.
kubectl apply -f - <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: $pod
  namespace: $NS
spec:
  restartPolicy: Never
  securityContext:
    runAsNonRoot: true
    runAsUser: $user
    runAsGroup: $user
    fsGroup: $user
  containers:
    - name: move
      image: $image
      command: ["sh", "-c"]
      args:
        - |
          set -e
          cd /volume
          [ -e $marker ] || { echo "nothing to move: no $marker at the volume root"; exit 0; }
          [ ! -e $dir/$marker ] || { echo "both the volume root and $dir/ hold data; not touching either" >&2; exit 1; }
          mkdir -p -m 700 $dir
          find . -mindepth 1 -maxdepth 1 ! -name lost+found ! -name $dir ! -name $marker -exec mv {} $dir/ \;
          mv $marker $dir/
          echo "moved to $dir/"
      volumeMounts:
        - name: volume
          mountPath: /volume
  volumes:
    - name: volume
      persistentVolumeClaim:
        claimName: $claim
YAML
for _ in $(seq 60); do
  phase=$(kubectl -n "$NS" get pod "$pod" -o jsonpath='{.status.phase}')
  [[ $phase == Succeeded || $phase == Failed ]] && break
  sleep 2
done
kubectl -n "$NS" logs "$pod" || true
[[ $phase == Succeeded ]] || { echo "move failed (pod $pod: $phase)" >&2; exit 1; }
kubectl -n "$NS" delete pod "$pod"
