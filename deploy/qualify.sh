#!/usr/bin/env bash
# Disposable kind/k3d only. No changes to an existing namespace.
set -euo pipefail
case "$(kubectl config current-context)" in kind-java-ci|k3d-java-ci) ;; *) exit 2;; esac
ns=java-qualification
kubectl create namespace "$ns"
k() { kubectl -n "$ns" "$@"; }
trap 'k get pods; k get events --sort-by=.lastTimestamp | tail -15' EXIT
d=$(mktemp -d)
umask 077
openssl rand -hex 32 > "$d/password"
tr -d '\n' < "$d/password" > "$d/key"
k create secret generic managed-db --from-file=password="$d/key"
k create deployment postgres --image=postgres:17
k patch deployment postgres --type=json -p='[{"op":"add","path":"/spec/template/spec/containers/0/env","value":[{"name":"POSTGRES_PASSWORD","valueFrom":{"secretKeyRef":{"name":"managed-db","key":"password"}}}]}]'
k expose deployment postgres --port=5432
k create deployment redis --image=redis:7-alpine
k expose deployment redis --port=6379
k rollout status deployment/postgres --timeout=180s
k rollout status deployment/redis --timeout=180s
for i in {1..60}; do k exec deployment/postgres -- pg_isready -U postgres -h 127.0.0.1 && break; sleep 2; done
cp -R examples/task "$d/tasks"
git -C "$d/tasks" init -b main
git -C "$d/tasks" add .
git -C "$d/tasks" -c user.name=QA -c user.email=ci@localhost commit -qm "cluster fixture"
git -C "$d/tasks" bundle create "$d/tasks.bundle" refs/heads/main
java -jar build/runtime.jar setup "$d/private" 9002 demo https://example.invalid/team/demo.git "$d/tasks" 2864,2860,2891,2892
jq '.cluster={"redis_host":"redis"} | .jdbc="jdbc:postgresql://postgres:5432/postgres" | .db_user="postgres" | .repositories.demo.path="/etc/qa/tasks.bundle"' "$d/private/config.json" > "$d/config.json"
k create secret generic managed-config --from-file="$d/config.json" --from-file="$d/tasks.bundle"
# Use a one-shot init pod with the exact controller policy and DB credentials.
kubectl create --dry-run=client -f deploy/controllers.yaml -o json |
 jq '{apiVersion:"v1",kind:"Pod",metadata:{name:"initialize"},spec:.spec.template.spec}
 | .spec.restartPolicy="Never" | del(.spec.containers[0].readinessProbe)
 | .spec.containers[0].args=["init","/etc/qa/config.json","/var/lib/qa"]' | k create -f -
k wait pod/initialize --for=jsonpath='{.status.phase}'=Succeeded --timeout=120s || { k logs initialize; exit 1; }
k apply -f deploy/controllers.yaml
k rollout status deployment/managed-java --timeout=180s
state() {
  printf 'Authorization: Bearer %s\n' "$(cat "$d/private/credentials/operator.token")" |
    k exec -i "$1" -- curl -fsS -H @- http://127.0.0.1:9080/internal/v3/cluster
}
pod=$(k get pods -l app=managed-java -o jsonpath='{.items[0].metadata.name}')
snapshot=$(state "$pod")
leader=$(jq -er .leader <<< "$snapshot")
epoch=$(jq -er .epoch <<< "$snapshot")
survivor=$(jq -er --arg old "$leader" '.members|keys[]|select(.!=$old)' <<< "$snapshot" | head -1)
api() {
  local pod=$1 role=$2 endpoint=$3 body=$4
  {
    if [ "$role" = operator ]; then
      printf 'Authorization: Bearer %s\\n' "$(cat "$d/private/credentials/operator.token")"
    else
      printf 'X-Nginx-QA-Scope-Token: %s\\n' "$(cat "$d/private/credentials/$role.token")"
    fi
  } | k exec -i "$pod" -- curl -fsS -H @- -H 'Content-Type: application/json' --data-binary "$body" "http://127.0.0.1:9080/api/v1/$endpoint"
}
descriptor='{"repository_id":"demo","ref":"refs/heads/main","manifest_path":"orchestration/sprint.json","idempotency_key":"cluster"}'
query='{"git_address":"https://example.invalid/team/demo.git","project_id":"9002","lease_seconds":300}'
sid=$(api "$leader" operator projects/9002/sprints/start-from-git "$descriptor" | jq -er .sprint_id)
card=$(api "$leader" 2864 agents/whoami/repository "$query")
aid=$(jq -er .active_task.id <<< "$card")
ack=$(jq -c '{id:.active_task.id,receipt:.delivery.receipt}' <<< "$card")
api "$leader" 2864 queue-deliveries/ack "$ack" >/dev/null
k delete pod "$leader" --wait=true
for i in {1..35}; do
  if state "$survivor" | jq -e --arg old "$leader" --argjson n "$epoch" '.leader!=$old and .epoch>$n' >/dev/null; then
    api "$survivor" operator projects/9002/sprints/start-from-git "$descriptor" |
      jq -e --arg sid "$sid" '.sprint_id==$sid and .deduplicated' >/dev/null
    api "$survivor" 2864 agents/whoami/repository "$query" |
      jq -e --arg aid "$aid" '.active_task.id==$aid and .delivery_acknowledged and .execution_authorized' >/dev/null
    echo 'PASS leader replacement, epoch fence, sprint replay and assignment ACK continuity'
    k rollout status deployment/managed-java --timeout=120s
    exit 0
  fi
  sleep 2
done
exit 1
