#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077
cd "$(dirname "$0")"
fail() { echo "$*" >&2; exit 1; }
[[ ${PROJECT:-} =~ ^[a-z][a-z0-9-]{4,28}[a-z0-9]$ && ${TRIAL:-} =~ ^trial-[0-9]{10}$ ]] ||
  fail 'Set PROJECT and TRIAL=trial-<10 digit epoch> first.'
export JARVIS_PROJECT="$PROJECT" JARVIS_TRIAL="$TRIAL"
region=asia-northeast1
name="jarvis-$TRIAL"
sa="$name@$PROJECT.iam.gserviceaccount.com"
role="JarvisFixed${TRIAL#trial-}"
registry="$region-docker.pkg.dev"
image="$registry/$PROJECT/$name/fixed"
base='node@sha256:115c0283a4266dd3efe6c0cd3841738842d8fd66fb8b4fd2eebbaee2ff7d27b8'
state="$HOME/.jarvis-fixed/$PROJECT/$TRIAL"
action=${1:-}
echo "$PROJECT / $region / $name / $action"
gc() { gcloud "$@" --project="$PROJECT" --quiet; }
service() { gc run services "$1" "$name" --region="$region" "${@:2}"; }
admin() { gc auth print-access-token | node gateway/cloud/admin.mjs --cloud "$@"; }
confirm() { [[ ${2:-} == "$1" ]] || fail "Confirmation required: $1"; }
owned() { [[ -f "$state/$1" ]] || fail "Missing local record: $1"; }
bind() {
  gc projects "$1-iam-policy-binding" "$PROJECT" --member="serviceAccount:$sa" \
    --role="projects/$PROJECT/roles/$role" --condition=None --format=none
}
private_check() {
  service describe --format=json | node -e '
    const s=JSON.parse(require("fs").readFileSync(0,"utf8"));
    const c=s.spec.template.spec, v=c.containers[0];
    const env=Object.fromEntries(v.env.map(x=>[x.name,x.value]));
    if(s.metadata.annotations?.["run.googleapis.com/invoker-iam-disabled"]==="true" ||
       s.status.latestReadyRevisionName!==s.status.latestCreatedRevisionName ||
       !s.status.latestReadyRevisionName || s.status.traffic?.length!==1 ||
       s.status.traffic[0].revisionName!==s.status.latestReadyRevisionName ||
       s.status.traffic[0].percent!==100 || c.serviceAccountName!==process.argv[1] ||
       c.containers.length!==1 || v.image!==process.argv[2] ||
       env.JARVIS_CLOSE_MS!==process.argv[3] || env.JARVIS_PROJECT!==process.env.JARVIS_PROJECT ||
       env.JARVIS_TRIAL!==process.env.JARVIS_TRIAL ||
       !/^https:\/\/[a-z0-9.-]+\.run\.app$/.test(s.status.url)) process.exit(1);
    console.log(s.status.url);
  ' "$sa" "$(cat "$state/image")" "$(cat "$state/close")" > "$state/url"
  service get-iam-policy --format=json | node -e '
    const p=JSON.parse(require("fs").readFileSync(0,"utf8"));
    if(p.bindings?.some(b=>b.members.some(m=>m==="allUsers"||m==="allAuthenticatedUsers"))) process.exit(1);
  '
}
stop_trial() {
  local rc=0
  if [[ -f "$state/service" ]]; then
    service update --invoker-iam-check || rc=1
  fi
  if [[ -f "$state/document" ]]; then
    admin stop || rc=1
  fi
  rm -f "$state/issued" "$state/aura.jarvis-host" "$state/probe.jarvis-host" || rc=1
  if ((rc)); then echo 'Stop incomplete. Check IAM and delete the trial service immediately.' >&2; fi
  return "$rc"
}
case "$action" in
  setup)
    confirm "$PROJECT" "${2:-}"
    mkdir -p "$(dirname "$state")"
    mkdir "$state" || fail 'Existing trial. Inspect it before proceeding.'
    gc services enable iam.googleapis.com cloudresourcemanager.googleapis.com \
      run.googleapis.com firestore.googleapis.com artifactregistry.googleapis.com
    gc firestore databases create --database='(default)' --location="$region" --type=firestore-native
    touch "$state/database"
    gc artifacts repositories create "$name" --location="$region" --repository-format=docker --immutable-tags
    touch "$state/repository"
    gc iam service-accounts create "$name"
    touch "$state/account"
    gc iam roles create "$role" --title="$name" --stage=GA \
      --permissions=datastore.databases.get,datastore.entities.get,datastore.entities.update
    touch "$state/role"
    bind add
    touch "$state/binding"
    ;;
  build)
    DOCKER_BUILDKIT=1 docker build --platform linux/amd64 --network none --build-arg NODE_IMAGE="$base" -t "$image:$TRIAL" gateway
    [[ $(docker image inspect "$image:$TRIAL" --format '{{.Os}}/{{.Architecture}} {{.Config.User}}') == 'linux/amd64 node' ]]
    # Start the actual image entry point with dummy settings and no external network.
    cid=$(docker run -d --platform linux/amd64 --pull=never --network none --read-only \
      -e K_SERVICE=fixture -e K_REVISION=local -e PORT=8080 -e JARVIS_PROJECT=demo-jarvis-host \
      -e JARVIS_TRIAL=local-test-01 -e JARVIS_CLOSE_MS="$(( ($(date +%s)+90)*1000 ))" "$image:$TRIAL")
    trap 'docker rm -f "$cid" >/dev/null' EXIT
    for i in {1..30}; do
      if docker logs "$cid" 2>&1 | grep -q 'Fixed response test ready'; then break; fi
      [[ $(docker inspect -f '{{.State.Running}}' "$cid") == true ]] || fail 'Entry point exited before ready. Check /app permissions.'
      sleep 1
    done
    docker exec "$cid" node --input-type=module -e '
      import fs from "node:fs";
      import assert from "node:assert/strict";
      assert.equal(process.arch,"x64");
      assert.notEqual(process.getuid(),0);
      assert.equal(Number(/^Uid:\s+(\d+)/m.exec(fs.readFileSync("/proc/1/status","utf8"))[1]),process.getuid());
      for (const path of ["/app","/app/cloud","/app/cloud/run.mjs","/app/cloud/firestore.mjs","/app/wav.mjs"]) {
        const dir=fs.statSync(path).isDirectory();
        assert.equal(fs.statSync(path).mode & 0o777,dir ? 0o755 : 0o644,path);
        fs.accessSync(path,dir ? fs.constants.X_OK : fs.constants.R_OK);
      }
      const r=await fetch("http://127.0.0.1:8080/v1/transcribe",{method:"POST",
        headers:{"X-Forwarded-Proto":"https"},signal:AbortSignal.timeout(5000)});
      assert.equal(r.status,401);
      console.log(process.version,process.arch,"entry point uid",process.getuid(),"HTTP",r.status);
    '
    ;;
  push)
    confirm "$PROJECT" "${2:-}"
    export DOCKER_CONFIG
    DOCKER_CONFIG=$(mktemp -d)
    trap 'rm -f "$DOCKER_CONFIG/config.json"; rmdir "$DOCKER_CONFIG" || true' EXIT
    gc auth configure-docker "$registry"
    docker push "$image:$TRIAL"
    ;;
  deploy)
    owned binding
    [[ ! -e "$state/service" ]] || fail 'Already deployed.'
    names=$(gc run services list --region="$region" --format='value(metadata.name)')
    [[ -z "$names" ]] || fail 'Expected an empty dedicated region.'
    digest=$(gc artifacts docker images describe "$image:$TRIAL" --format='value(image_summary.digest)')
    [[ "$digest" =~ ^sha256:[a-f0-9]{64}$ ]] || fail 'No immutable image digest.'
    echo "$image@$digest" > "$state/image"
    close=$(node -p 'Date.now()+900000')
    echo "$close" > "$state/close"
    gc run deploy "$name" --image="$image@$digest" --region="$region" --service-account="$sa" \
      --port=8080 --min-instances=0 --max-instances=1 --concurrency=1 --timeout=15s \
      --no-allow-unauthenticated --invoker-iam-check \
      --set-env-vars="JARVIS_PROJECT=$PROJECT,JARVIS_TRIAL=$TRIAL,JARVIS_CLOSE_MS=$close"
    touch "$state/service"
    private_check
    cat "$state/url"
    ;;
  issue)
    owned service
    [[ ! -e "$state/document" ]] || fail 'Already initialized.'
    private_check
    now=$(date +%s)
    (( now+310 < $(cat "$state/close")/1000 )) || fail 'Less than a full trial remains.'
    echo "$((now+300))" > "$state/end"
    admin init "$(cat "$state/url")"
    touch "$state/document"
    admin issue aura "$state/aura.jarvis-host"
    admin issue probe "$state/probe.jarvis-host"
    touch "$state/issued"
    echo "$state/aura.jarvis-host"
    ;;
  publish)
    confirm "PUBLIC-$TRIAL" "${2:-}"
    owned issued
    private_check
    end=$(cat "$state/end")
    [[ "$end" =~ ^[0-9]{10}$ ]] || fail 'Invalid end.'
    now=$(date +%s)
    (( now < end && end <= now+300 )) || fail 'Expired.'
    mkdir "$state/once"
    trap 'stop_trial || exit 1' EXIT
    trap 'exit 130' INT TERM HUP
    service update --no-invoker-iam-check
    echo 'Temporarily reachable. Ctrl+C to close early.'
    while [[ -f "$state/issued" ]] && (( $(date +%s) < end )); do sleep 1; done
    ;;
  probe)
    owned issued
    [[ -d "$state/once" ]] || fail 'Not opened.'
    url=$(cat "$state/url")
    probe() { node gateway/cloud/probe.mjs --cloud "$url" "$state/probe.jarvis-host"; }
    probe || { stop_trial; fail 'Probe failed.'; }
    admin revoke probe || { stop_trial; fail 'Revoke failed.'; }
    result=$(probe) && { stop_trial; fail 'Revoked token accepted.'; }
    [[ "$result" == 'Host test HTTP 401' ]] || { stop_trial; fail 'Expected 401.'; }
    echo "$result"
    rm -f "$state/probe.jarvis-host"
    ;;
  stop)
    [[ -d "$state" ]] || fail 'No state. Use emergency procedure.'
    stop_trial
    ;;
  delete)
    confirm "DELETE-$TRIAL" "${2:-}"
    [[ -d "$state" ]] || fail 'No state. Inspect manually.'
    stop_trial || echo 'Continuing service removal.' >&2
    rc=0
    remove_owned() {
      local record="$state/$1"
      shift
      if [[ -f "$record" ]]; then
        if "$@"; then rm -f "$record"; else rc=1; fi
      fi
    }
    remove_owned service service delete
    remove_owned document admin delete
    remove_owned repository gc artifacts repositories delete "$name" --location="$region"
    remove_owned binding bind remove
    remove_owned role gc iam roles delete "$role"
    remove_owned account gc iam service-accounts delete "$sa"
    exit "$rc"
    ;;
  delete-db)
    confirm "EMPTY-DB-$PROJECT" "${2:-}"
    owned database
    [[ ! -e "$state/service" && ! -e "$state/document" ]] || fail 'Delete trial first.'
    gc firestore databases delete --database='(default)'
    rm -f "$state/database"
    ;;
  *) fail 'Choose setup, build, push, deploy, issue, publish, probe, stop, delete or delete-db.' ;;
esac
