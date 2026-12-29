#!/bin/bash
# HAD-01. Preserve the smoke volume. Remove this run's app tag only after the last shutdown.
set +x # Even when invoked with bash -x, never trace temporary credentials.
set -euo pipefail
umask 077
fail() { echo "Smoke check failed: $*" >&2; exit 1; }
[[ $# == 0 || ( $# == 1 && $1 == --no-cache ) ]] || fail "usage: bash scripts/smoke.sh [--no-cache]"
for tool in docker openssl jq curl nc; do command -v "$tool" >/dev/null || fail "missing $tool"; done
[[ -f docker-compose.yml && -f backend/docker/appointment-service/init.sql ]] || fail "run from the project root"
nc -z -w 1 127.0.0.1 8080 && fail "port 8080 is occupied"

# Ignore inherited DB, profile, Compose override, Docker host and proxy settings.
docker_cli=(env -i PATH="$PATH" HOME="$HOME" docker)
engine() { "${docker_cli[@]}" "$@"; }
endpoint=$(engine context inspect --format '{{.Endpoints.docker.Host}}')
[[ $endpoint == unix://* ]] || fail "a local Unix-socket Docker context is required"
docker_cli+=(--host "$endpoint")
project=had01_$(openssl rand -hex 12)
volume=${project}_postgres_data
network=${project}_default
image_tag="${project}-appointment-service:latest"
app_image_id=''
tag_id() { engine image ls --no-trunc --quiet "$image_tag"; }
used=$(tag_id)
[[ -z $used ]] || fail "application image tag already exists"
found=$(engine container ls -aq --filter "label=com.docker.compose.project=$project")
[[ -z $found ]] || fail "project already has containers"
for resource in network volume; do
    found=$(engine "$resource" ls --filter "label=com.docker.compose.project=$project" -q)
    [[ -z $found ]] || fail "project already in use"
done
used=$(engine volume ls -q --filter "name=$volume")
[[ -z $used ]] || fail "volume already exists"
used=$(engine network ls -q --filter "name=$network")
[[ -z $used ]] || fail "network already exists"

[[ ! -L build ]] || fail "private smoke settings require a local build directory"
mkdir -p build
work=$(mktemp -d "$PWD/build/had01.XXXXXXXX")
started=''
pending=''
file=docker-compose.yml
compose_cli=("${docker_cli[@]}" compose -p "$project" --env-file "$work/env")
compose() { "${compose_cli[@]}" -f "$file" "$@"; }
owner() {
    local label
    label=$(engine inspect --format '{{index .Config.Labels "com.docker.compose.project"}}/{{index .Config.Labels "com.docker.compose.service"}}' "$1") || return 1
    [[ $label == "$project/$2" ]]
}
remove_smoke_tag() {
    local current identity remaining
    current=$(tag_id) || return 1
    [[ -n $current ]] || return 0 # Build failed before creating a tag.
    # Even partial startup must have both Compose build labels. A replaced tag is not ours.
    identity=$(engine image inspect --format '{{index .Config.Labels "com.docker.compose.project"}}/{{index .Config.Labels "com.docker.compose.service"}}/{{.Id}}' "$image_tag") || return 1
    [[ $identity == "$project/appointment-service/$current" ]] || return 1
    [[ -z $app_image_id || $current == "$app_image_id" ]] || return 1
    engine image rm --no-prune "$image_tag" >/dev/null || return 1
    remaining=$(tag_id) || return 1
    [[ -z $remaining ]] || return 1
    echo "Verified removal of this run's application image tag"
}
shutdown() {
    local services service deadline
    services=$(engine container ls -a --filter "label=com.docker.compose.project=$project" \
        --format '{{.Label "com.docker.compose.service"}}') || return 1
    for service in $services; do
        [[ $service == db || $service == appointment-service ]] || return 1
    done
    compose down --timeout 30 || return 1
    deadline=$((SECONDS + 15))
    while nc -z -w 1 127.0.0.1 8080; do
        ((SECONDS < deadline)) || { echo "Port 8080 still occupied" >&2; return 1; }
        sleep 1
    done
}
cleanup() {
    local result=$? deadline=$((SECONDS + 10))
    if [[ -n $pending ]]; then
        # An early failure may have left our own Compose CLI waiting for the readiness gate.
        kill -TERM "$pending" 2>/dev/null || true
        while kill -0 "$pending" 2>/dev/null && ((SECONDS < deadline)); do sleep 1; done
        kill -KILL "$pending" 2>/dev/null || true
        wait "$pending" 2>/dev/null || result=1
    fi
    if [[ -n $started ]]; then
        if ! shutdown || ! remove_smoke_tag; then
            echo "Cleanup unverified. Check isolated project $project and tag $image_tag manually" >&2
            result=1
        fi
        echo "Volume retained if created: $volume"
    fi
    rm -f "$work/env" "$work/delay.yml"
    rmdir "$work"
    exit "$result"
}
trap cleanup EXIT
trap 'exit 1' INT TERM
# The ignored build directory is excluded from the Docker context. Nothing is sourced.
unset role password admin
role=demo_$(openssl rand -hex 8)
password=$(openssl rand -hex 24)
admin=$(openssl rand -hex 24)
printf 'DB_USERNAME=%s\nDB_PASSWORD=%s\nPOSTGRES_PASSWORD=%s\n' "$role" "$password" "$admin" > "$work/env"
unset role password admin

check_profiles() {
    local profile expected actual
    expected=$'appointment-service\ndb'
    for profile in $1; do
        expected="$expected"$'\n'"$profile-service"
        set -- "$@" --profile "$profile"
    done
    shift
    compose "$@" config --quiet
    actual=$(compose "$@" config --services | sort)
    [[ $actual == "$(printf '%s\n' "$expected" | sort)" ]] || fail "$file selected unexpected services"
}
for file in docker-compose.example.yml docker-compose.yml; do
    for profiles in '' prediction analytics model 'prediction analytics' 'prediction model' \
            'analytics model' 'prediction analytics model'; do
        check_profiles "$profiles"
    done
    compose --profile '*' config --format json | jq -e '
        .services as $services |
        all(["prediction","analytics","model"][]; . as $profile | $services[$profile+"-service"] |
            .profiles==[$profile] and (.ports | length==0) and ((.depends_on // {} | keys) - ["db"] | length==0))
    ' >/dev/null || fail "$file has an exposed or coupled optional service"
done

# Check the rendered targets privately before building or starting anything.
compose config --format json | jq -e --arg project "$project" --arg root "$PWD" --rawfile settings "$work/env" '
    ($settings | split("\n") | map(select(length > 0) | split("=") | {(.[0]): .[1]}) | add) as $env |
    .services.db as $db | .services["appointment-service"] as $app |
    .name == $project and (.networks | keys == ["default"]) and
    .networks.default.name == ($project + "_default") and
    (.volumes | keys == ["postgres_data"]) and .volumes.postgres_data.name == ($project + "_postgres_data") and
    (.networks.default.external or .volumes.postgres_data.external or .volumes.postgres_data.driver_opts | not) and
    all(.services[]; (.networks | keys == ["default"]) and (.container_name | not)) and
    $db.image == "postgres:15-alpine" and ($db.ports | not) and ($db.volumes | length == 2) and
    any($db.volumes[]; .type=="volume" and .source=="postgres_data" and .target=="/var/lib/postgresql/data") and
    any($db.volumes[]; .type=="bind" and .source==($root + "/backend/docker/appointment-service/init.sql")
        and .read_only and .target=="/docker-entrypoint-initdb.d/01-appointments.sql") and
    ($db.environment | contains($env)) and $db.environment.POSTGRES_DB == "healthcare" and
    $db.environment.POSTGRES_USER=="postgres" and ($app.environment | has("POSTGRES_PASSWORD") | not) and
    all($app.environment[]; contains($env.POSTGRES_PASSWORD) | not) and
    $app.build.context == $root and ($app.image | not) and ($app.build.tags | not) and ($app.volumes | not) and
    ($app.depends_on | keys == ["db"]) and $app.depends_on.db.condition == "service_healthy" and
    ($app.ports | length == 1) and ($app.ports[0] | .host_ip=="127.0.0.1" and .published=="8080" and .target==8080) and
    ($app.environment | .SPRING_DATASOURCE_URL=="jdbc:postgresql://db:5432/healthcare" and
        .SPRING_DATASOURCE_USERNAME==$env.DB_USERNAME and .SPRING_DATASOURCE_PASSWORD==$env.DB_PASSWORD and
        .ML_SERVICE_URL=="prediction-service" and .ML_SERVICE_PORT=="50051")
' >/dev/null || fail "unsafe project configuration"
echo "Validated both Compose files, all profile combinations and isolated targets for $project"

health() {
    local reply deadline=$((SECONDS + 45))
    until ((SECONDS >= deadline)); do
        reply=$(curl -q --noproxy '*' --max-time 6 -s -w '%{http_code}' http://127.0.0.1:8080/health) || reply=''
        if [[ $reply == "{\"status\":\"$2\"}$1" ]]; then echo "Health $1 $2"; return; fi
        sleep 1
    done
    fail "expected exact health $1 $2 within 45s"
}
check_stack() {
    local services current
    services=$(compose ps --services --status running | sort)
    [[ $services == $'appointment-service\ndb' ]] || fail "unexpected running services"
    db=$(compose ps -q db)
    app=$(compose ps -q appointment-service)
    owner "$db" db && owner "$app" appointment-service || fail "unexpected container owner"
    current=$(tag_id)
    [[ -n $current && $current == "$(engine inspect --format '{{.Image}}' "$app")" ]] ||
        fail "container does not use this project's application image"
    [[ -z $app_image_id || $current == "$app_image_id" ]] || fail "application image changed on recreation"
    app_image_id=$current
    [[ $(engine exec "$app" id -u) =~ ^[1-9][0-9]*$ ]] || fail "runtime user must be non-root"
    engine inspect "$db" "$app" | jq -e --arg volume "$volume" --arg network "$network" '
        all(.[]; .State.Health.Status=="healthy" and (.NetworkSettings.Networks | keys == [$network])) and
        any(.[0].Mounts[]; .Name==$volume and .Destination=="/var/lib/postgresql/data") and
        (.[0].HostConfig.PortBindings | length == 0) and
        .[1].HostConfig.PortBindings=={"8080/tcp":[{"HostIp":"127.0.0.1","HostPort":"8080"}]}
    ' >/dev/null || fail "runtime health, volume, network or port mismatch"
    [[ $(sql <<< "SELECT NOT rolsuper AND NOT pg_has_role(current_user,'postgres','MEMBER')
        AND NOT has_schema_privilege(current_user,'public','CREATE') FROM pg_roles WHERE rolname=current_user") == t ]] ||
        fail "application database role is not isolated from owner privileges"
    health 200 UP
    [[ $(engine exec "$app" curl -q --noproxy '*' -fsS --max-time 6 http://127.0.0.1:8080/health) == '{"status":"UP"}' ]] ||
        fail "in-container health"
}
rpc() {
    # Uncompressed gRPC frame with a three-byte protobuf string field containing ID "7".
    printf '\000\000\000\000\003%b\0017' "$2" | engine exec -i "$app" curl -q --http2-prior-knowledge \
        --noproxy '*' --max-time 6 -fsS -D - -o /dev/null -H 'content-type: application/grpc' -H 'te: trailers' \
        --data-binary @- "http://appointment-service:9090/healthcare.appointment.v1.AppointmentService/$1" |
        tr -d '\r' | grep -ix "grpc-status: $3" >/dev/null || fail "expected $1 gRPC status $3"
}
sql() {
    engine exec -i "$db" sh -ec 'export PGPASSWORD="$DB_PASSWORD" PGCONNECT_TIMEOUT=3 PGOPTIONS="-c statement_timeout=5000"
        exec psql -XqwAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U "$DB_USERNAME" -d "$POSTGRES_DB"' 2>/dev/null
}
check_logs() {
    { engine logs "$app" 2>&1 && engine logs "$db" 2>&1 &&
        engine inspect --format '{{json .State.Health.Log}}' "$app" "$db"; } |
    jq -Rse --rawfile settings "$work/env" '
        . as $logs | ($settings | split("\n") | map(select(length > 0) | split("=")[1])) as $credentials |
        all(($credentials + ["jdbc:postgresql:", "smoke-patient"])[]; . as $text | $logs | contains($text) | not)
    ' >/dev/null || fail "could not verify log privacy"
}

started=yes
if [[ ${1:-} == --no-cache ]]; then compose build --no-cache appointment-service; fi
compose up -d --build --wait --wait-timeout 150
compose ps
check_stack
rpc GetAppointment '\012' 5
rpc PredictNoShow '\022' 14
echo "Private gRPC returned NOT_FOUND and UNAVAILABLE"
before=$(engine inspect --format '{{.State.StartedAt}}' "$app")
owner "$db" db || fail "refusing to stop unverified database"
engine stop -t 20 "$db" >/dev/null
health 503 DOWN
engine start "$db" >/dev/null
health 200 UP
[[ $(compose ps -q appointment-service) == "$app" && $(engine inspect --format '{{.State.StartedAt}}' "$app") == "$before" ]] ||
    fail "application restarted during recovery"
marker=smoke-patient-$(openssl rand -hex 16)
id=$(sql <<SQL
INSERT INTO appointments (patient_id, provider_id, start_time, end_time, status, type, created_at, updated_at)
VALUES ('$marker', 'smoke-provider', '2030-01-15 10:00', '2030-01-15 10:30', 0, 0, now(), now()) RETURNING id;
SQL
) || fail "synthetic insert"
[[ $id =~ ^[1-9][0-9]*$ ]] || fail "expected a generated ID"
check_logs
old_db=$db
old_app=$app
shutdown

# Hold PostgreSQL until a real readiness probe has failed. Spring must still be waiting.
cat > "$work/delay.yml" <<'YAML'
services:
  db:
    entrypoint: [sh, -ec, "until test -f /tmp/release; do sleep 0.2; done; exec docker-entrypoint.sh postgres"]
YAML
"${compose_cli[@]}" -f "$file" -f "$work/delay.yml" up -d --no-build --wait --wait-timeout 150 &
pending=$!
deadline=$((SECONDS + 45))
while ((SECONDS < deadline)); do
    db=$(compose ps -a -q db)
    if [[ -n $db ]] && owner "$db" db &&
        engine inspect "$db" | jq -e 'any(.[0].State.Health.Log[]?; .ExitCode > 0)' >/dev/null; then
        [[ -z $(compose ps --status running -q appointment-service) ]] || fail "Spring started before readiness"
        engine exec "$db" touch /tmp/release
        break
    fi
    sleep 1
done
((SECONDS < deadline)) || fail "no delayed readiness failure observed"
wait "$pending"
pending=''
check_stack
[[ $app != "$old_app" && $db != "$old_db" ]] || fail "both containers must be recreated"
persisted=$(sql <<< "SELECT id FROM appointments WHERE id=$id AND patient_id='$marker'") || fail "persistence query"
[[ $persisted == "$id" ]] || fail "synthetic ID and unique marker did not survive recreation"
check_logs
echo "Delayed readiness, generated ID and unique marker verified after recreation on the same volume"
