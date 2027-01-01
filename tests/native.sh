#!/usr/bin/env bash
# Disposable CI. Real PID 1, private network namespace, no test flags in C++.
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
d=$(mktemp -d)
mkdir -p "$d"/{bin,jobs,private,pool-control,pool-state,slot-a,state,work,artifacts,results}
for name in managed_pool managed_supervisor; do
  g++ -std=c++17 -O2 -static "native/$name.cpp" -o "$d/bin/$name"
done
g++ -std=c++17 -O2 -static tests/native_job.cpp -o "$d/jobs/check"
printf 'check\t1\t/jobs/check\n' > "$d/jobs.tsv"
cp -R examples/task "$d/private/task"
process='{"command":["diagnostic-check"],"cwd":".","environment":{}}'
manifest="$d/private/task/orchestration/sprint.json"
jq --argjson spec "$process" '.nodes[0].workspace.process=$spec' "$manifest" > "$d/graph"
mv "$d/graph" "$manifest"
mapping=$(printf '[%s,{}]' "$process" | sha256sum | cut -d' ' -f1)
git -C "$d/private/task" init -b main
git -C "$d/private/task" add .
git -C "$d/private/task" -c user.name=CI -c user.email=ci@localhost commit -qm initial
git clone --bare "$d/private/task" "$d/private/mirror"
job='{"job":"check","cpu_percent":50,"memory_bytes":268435456,"process_count":64,"wall_time_seconds":90,"max_attempts":1,"port":8123,"health_path":"/live","startup_seconds":30,"backoff_seconds":1,"auto":true}'
job=$(jq -c --arg value "$mapping" '.process_sha256=$value' <<< "$job")
docker run --rm -u 0 -v "$d:/ci" --entrypoint sh qa-java:test -ec '
  cd /ci
  chown -R 10001:10001 private pool-state pool-control
  chown 0:10001 artifacts results slot-a
  chown 0:0 state work
  chmod 0770 artifacts
  chmod 0750 results slot-a
  chmod 0700 state
  chmod 0711 work
'
common=(--network none --read-only --tmpfs /tmp --security-opt no-new-privileges --cap-drop ALL)
app=(-u 10001:10001 -v "$d/private:/qa")
docker run --rm "${common[@]}" "${app[@]}" qa-java:test setup /qa/local 9002 demo https://example.invalid/team/demo.git /qa/mirror 2864,2860,2891,2892
docker run --rm "${app[@]}" --entrypoint cat qa-java:test /qa/local/config.json |
  jq --argjson job "$job" '.pool={socket:"/pool-control/pool.sock",artifacts:"/managed-artifacts",results:"/managed-results",share_group:true,jobs:{build:$job}}' > "$d/config.json"
cleanup() {
  for name in java-ci pool-ci worker-ci; do docker logs "$name" || true; docker rm -f "$name" || true; done
}
trap cleanup EXIT
docker run -d --name worker-ci "${common[@]}" -u 0 --group-add 10001 --restart always \
  --cap-add CHOWN --cap-add SETUID --cap-add SETGID --cap-add KILL --cap-add FOWNER \
  --cpus .5 --memory 256m --memory-swap 256m --pids-limit 64 \
  -e NGINX_QA_SUPERVISOR_MANAGED_ONLY=1 -e NGINX_QA_SUPERVISOR_SLOT=slot-a \
  -v "$d/bin:/tools:ro" -v "$d/jobs:/jobs:ro" -v "$d/jobs.tsv:/config/jobs.tsv:ro" \
  -v "$d/state:/state" -v "$d/work:/poolwork" -v "$d/slot-a:/control" \
  -v "$d/artifacts:/managed-artifacts:ro" -v "$d/results:/managed-results" \
  --entrypoint /tools/managed_supervisor qa-java:test
docker run -d --name pool-ci "${common[@]}" -u 10001:10001 -e NGINX_QA_POOL_SLOTS=slot-a \
  -v "$d/bin:/tools:ro" -v "$d/slot-a:/executors/slot-a:ro" -v "$d/pool-control:/pool-control" \
  -v "$d/pool-state:/pool-state" --entrypoint /tools/managed_pool qa-java:test
docker run -d --name java-ci "${common[@]}" "${app[@]}" -v "$d/config.json:/etc/qa/config.json:ro" \
  -v "$d/pool-control:/pool-control:ro" -v "$d/artifacts:/managed-artifacts" -v "$d/results:/managed-results:ro" \
  qa-java:test serve /etc/qa/config.json /qa/local/data
docker exec java-ci curl --retry 15 --retry-delay 1 --retry-connrefused -fsS http://127.0.0.1:9080/healthz
api() {
  local header="X-Nginx-QA-Scope-Token: "
  if test "$1" = operator; then header="Authorization: Bearer "; fi
  printf '%s%s\n' "$header" "$(docker exec java-ci cat "/qa/local/credentials/$1.token")" |
    docker exec -i java-ci curl -fsS -H @- -H 'Content-Type: application/json' "${@:3}" "http://127.0.0.1:9080/api/v1/$2"
}
sid=$(api operator projects/9002/sprints/start-from-git -d '{"repository_id":"demo","ref":"refs/heads/main","manifest_path":"orchestration/sprint.json","idempotency_key":"one"}' | jq -er .sprint_id)
query='{"git_address":"https://example.invalid/team/demo.git","project_id":"9002","lease_seconds":300}'
card=$(api 2864 agents/whoami/repository -d "$query")
aid=$(jq -er .active_task.id <<< "$card")
api 2864 queue-deliveries/ack -d "$(jq -c '{id:.active_task.id,receipt:.delivery.receipt}' <<< "$card")" >/dev/null
for _ in {1..45}; do
  assignment=$(api operator "projects/9002/sprints/$sid" | jq -c '.assignments[0]')
  phase=$(jq -r .attempt.phase <<< "$assignment")
  echo "phase $phase"
  if jq -e '.staged.head' <<< "$assignment" >/dev/null; then break; fi
  if test "$phase" = failed; then jq .attempt.snapshot.reason <<< "$assignment"; exit 1; fi
  sleep 2
done
head=$(jq -er .staged.head <<< "$assignment")
base=$(jq -er .assignment.initial_head_commit <<< "$card")
test "$head" != "$base"
body=$(jq -nc --arg id "$aid" --arg head "$head" --arg base "$base" '{assignment_id:$id,git_commit:$head,from_commit:$base,git_branch:"agent/demo",status:"DONE",result:"checked"}')
api 2864 projects/9002/agents/2864/whoami -d "$body" | jq -e '.status=="REVIEWS_PENDING"'
review=$(api 2891 agents/whoami/repository -d "$query")
api 2891 queue-deliveries/ack -d "$(jq -c '{id:.active_task.id,receipt:.delivery.receipt}' <<< "$review")" >/dev/null
api 2891 "projects/9002/assignments/$(jq -er .active_task.id <<< "$review")/input-bundle" > "$d/output.bundle"
git clone -q "$d/output.bundle" "$d/result"
test "$(git -C "$d/result" rev-parse HEAD)" = "$head"
grep -qx 'checked by isolated worker' "$d/result/native.txt"
echo 'PASS Java, production pool and supervisor, cgroup v2, health, restart, Git collection and review delivery'
