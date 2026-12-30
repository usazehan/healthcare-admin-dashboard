#!/bin/bash
# Preserve the smoke volume. Remove this run's app tag only after the last shutdown.
set +x # Even when invoked with bash -x, never trace temporary credentials.
set -euo pipefail
umask 077
fail() { echo "Smoke check failed: $*" >&2; exit 1; }
[[ $# == 0 || ( $# == 1 && $1 == --no-cache ) ]] || fail "usage: bash scripts/smoke.sh [--no-cache]"
for tool in docker openssl jq curl nc unzip cmp; do command -v "$tool" >/dev/null || fail "missing $tool"; done
[[ -f docker-compose.yml && -f backend/docker/appointment-service/init.sql ]] || fail "run from the project root"
nc -z -w 1 127.0.0.1 8080 && fail "port 8080 is occupied"

# Ignore inherited DB, profile, Compose override, Docker host and proxy settings.
docker_cli=(env -i PATH="$PATH" HOME="$HOME" docker)
engine() { "${docker_cli[@]}" "$@"; }
endpoint=$(engine context inspect --format '{{.Endpoints.docker.Host}}')
[[ $endpoint == unix://* ]] || fail "a local Unix-socket Docker context is required"
docker_cli+=(--host "$endpoint")
project=had02_$(openssl rand -hex 12)
volume=${project}_postgres_data_v1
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
work=$(mktemp -d "$PWD/build/had02.XXXXXXXX")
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
    rm -f "$work/env" "$work/delay.yml" "$work/rejected.log" "$work/app.jar" "$work/entries" "$work/markers"
    rmdir "$work"
    exit "$result"
}
trap cleanup EXIT
trap 'exit 1' INT TERM
# The ignored build directory is excluded from the Docker context. Nothing is sourced.
random_setting() {
    local value
    value=$(openssl rand -hex "$2")
    printf '%s=%s%s\n' "$1" "${3:-}" "$value"
}
{
    random_setting DB_USERNAME 8 demo_
    random_setting DB_PASSWORD 24
    random_setting MIGRATION_USERNAME 8 migrate_
    random_setting MIGRATION_PASSWORD 24
    random_setting POSTGRES_PASSWORD 24
    random_setting DB_TARGET_ID 16
} > "$work/env"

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
# Check the rendered targets privately before building or starting anything.
check_targets() {
    compose config --format json | jq -e --arg project "$project" --arg root "$PWD" --rawfile settings "$work/env" '
    ($settings | split("\n") | map(select(length > 0) | split("=") | {(.[0]): .[1]}) | add) as $env |
    .services.db as $db | .services["appointment-service"] as $app |
    .name == $project and (.networks | keys == ["default"]) and
    .networks.default.name == ($project + "_default") and
    (.volumes | keys == ["postgres_data_v1"]) and .volumes.postgres_data_v1.name == ($project + "_postgres_data_v1") and
    (.networks.default.external or .volumes.postgres_data_v1.external or .volumes.postgres_data_v1.driver_opts | not) and
    all(.services[]; (.networks | keys == ["default"]) and (.container_name | not)) and
    $db.image == "postgres:15-alpine" and ($db.ports | not) and ($db.volumes | length == 2) and
    any($db.volumes[]; .type=="volume" and .source=="postgres_data_v1" and .target=="/var/lib/postgresql/data") and
    any($db.volumes[]; .type=="bind" and .source==($root + "/backend/docker/appointment-service/init.sql")
        and .read_only and .target=="/docker-entrypoint-initdb.d/01-appointments.sql") and
    $db.environment == ($env + {POSTGRES_DB:"healthcare",POSTGRES_USER:"postgres",
        POSTGRES_INITDB_ARGS:"--auth-host=scram-sha-256"}) and
    ($app.environment | has("POSTGRES_PASSWORD") | not) and
    all($app.environment[]; contains($env.POSTGRES_PASSWORD) | not) and
    $app.build.context == $root and ($app.image | not) and ($app.build.tags | not) and ($app.volumes | not) and
    ($app.depends_on | keys == ["db"]) and $app.depends_on.db.condition == "service_healthy" and
    ($app.ports | length == 1) and ($app.ports[0] | .host_ip=="127.0.0.1" and .published=="8080" and .target==8080) and
    ($app.environment | .SPRING_DATASOURCE_URL=="jdbc:postgresql://db:5432/healthcare" and
        .SPRING_DATASOURCE_USERNAME==$env.DB_USERNAME and .SPRING_DATASOURCE_PASSWORD==$env.DB_PASSWORD and
        .SPRING_FLYWAY_URL==.SPRING_DATASOURCE_URL and .SPRING_FLYWAY_USER==$env.MIGRATION_USERNAME and
        .SPRING_FLYWAY_PASSWORD==$env.MIGRATION_PASSWORD and .DB_TARGET_ID==$env.DB_TARGET_ID and
        .ML_SERVICE_URL=="prediction-service" and .ML_SERVICE_PORT=="50051")
    ' >/dev/null || fail "$file has unsafe project configuration"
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
    check_targets
done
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
        AND current_schema()='public' AND NOT has_schema_privilege(current_user,'public','CREATE')
        AND NOT has_table_privilege('public.flyway_schema_history','SELECT,INSERT,UPDATE,DELETE,TRUNCATE')
        FROM pg_roles WHERE rolname=current_user") == t ]] ||
        fail "application database role is not isolated from owner privileges"
    [[ $(sql migration <<'SQL'
\getenv target DB_TARGET_ID
\getenv runtime DB_USERNAME
SELECT current_schema()='public' AND migration_user=current_user AND runtime_user=:'runtime'
    AND target_id=:'target' AND NOT pg_has_role(runtime_user,migration_user,'MEMBER')
    AND (SELECT count(*)=1 AND bool_and(version='1' AND success AND installed_by=current_user
        AND script='V1__appointments.sql') FROM public.flyway_schema_history)
    AND (SELECT count(*)=2 FROM pg_tables WHERE schemaname='public' AND tableowner=current_user
        AND tablename IN ('appointments','flyway_schema_history'))
FROM bootstrap.target;
SQL
    ) == t ]] || fail "unexpected V1 owner, history or target"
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
    engine exec -i "$db" sh -ec '
        if [ "$1" = migration ]; then DB_USERNAME_LOGIN=$MIGRATION_USERNAME; PGPASSWORD=$MIGRATION_PASSWORD
        else DB_USERNAME_LOGIN=$DB_USERNAME; PGPASSWORD=$DB_PASSWORD; fi
        export PGPASSWORD PGCONNECT_TIMEOUT=3 PGOPTIONS="-c statement_timeout=5000"
        exec psql -XqwAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U "$DB_USERNAME_LOGIN" -d "$POSTGRES_DB"' \
        sql "${1:-runtime}" 2>/dev/null
}
check_privacy() {
    jq -Rse --rawfile settings "$work/env" '
        . as $logs | ($settings | split("\n") | map(select(length > 0) | split("=")[1])) as $credentials |
        all(($credentials + ["jdbc:postgresql:", "smoke-patient", "fa11ed00fa11ed00fa11ed00fa11ed00"])[]; . as $text | $logs | contains($text) | not)
    ' >/dev/null || fail "could not verify log privacy"
}
check_logs() {
    { engine logs "$app" 2>&1 && engine logs "$db" 2>&1 &&
        engine inspect --format '{{json .State.Health.Log}}' "$app" "$db"; } | check_privacy
}
check_wrong_target() {
    # Keep the owned, healthy database and both logins unchanged. No host ports for this one-off.
    local empty="SELECT to_regclass('public.appointments') IS NULL AND to_regclass('public.flyway_schema_history') IS NULL"
    [[ $(sql <<< "$empty") == t ]] || fail "nonempty smoke target before first startup"
    if compose run --rm -T --no-deps --entrypoint timeout -e DB_TARGET_ID=fa11ed00fa11ed00fa11ed00fa11ed00 \
        appointment-service 45 java -jar app.jar > "$work/rejected.log" 2>&1; then
        fail "wrong target accepted"
    else
        [[ $? == 1 ]] || fail "wrong target probe failed or timed out"
    fi
    grep -Fq 'V1 target rejected' "$work/rejected.log" || fail "missing target rejection"
    check_privacy < "$work/rejected.log"
    [[ $(sql <<< "$empty") == t ]] || fail "wrong target was modified"
    echo "Rejected a mismatched target on a healthy database before creating history or appointments"
}
check_jar() {
    local v1=db/migration/V1__appointments.sql
    engine cp "$app:/app/app.jar" "$work/app.jar"
    unzip -Z1 "$work/app.jar" > "$work/entries"
    [[ $(grep -E '^BOOT-INF/classes/db/migration/.+[^/]$' "$work/entries") == "BOOT-INF/classes/$v1" ]] ||
        fail "unexpected migration resources"
    unzip -p "$work/app.jar" "BOOT-INF/classes/$v1" |
        cmp -s - "backend/core/appointment-service/src/main/resources/$v1" || fail "packaged V1 differs from source"
    if grep -Eq '(^|/)(V2__|\.env|TestDatabaseGuard|DisposablePostgres|.*Test\.class)|^BOOT-INF/classes/META-INF/spring.factories' "$work/entries"; then
        fail "test or unintended resource packaged"
    fi
    cut -d= -f2- "$work/env" > "$work/markers"
    if unzip -p "$work/app.jar" | LC_ALL=C grep -aF -f "$work/markers" >/dev/null; then
        fail "smoke credentials packaged"
    else
        [[ ${PIPESTATUS[*]} == '0 1' ]] || fail "could not scan packaged JAR"
    fi
    grep -Fxq 'BOOT-INF/lib/flyway-core-9.22.3.jar' "$work/entries" || fail "unexpected Flyway version"
    grep -Fxq 'BOOT-INF/lib/postgresql-42.6.0.jar' "$work/entries" || fail "unexpected PostgreSQL driver"
    echo "Verified single byte-identical V1, Flyway 9.22.3, pgJDBC 42.6.0 and checked JAR for test fixtures and credentials"
}

started=yes
compose build "$@" appointment-service
app_image_id=$(tag_id)
[[ -n $app_image_id ]] || fail "missing built application image"
compose up -d --wait --wait-timeout 150 db
db=$(compose ps -q db)
owner "$db" db || fail "unexpected database owner"
check_wrong_target
compose up -d --no-build --wait --wait-timeout 150
compose ps
check_stack
check_jar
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
    entrypoint: [sh, -ec, 'until test -f /tmp/release; do sleep 0.2; done; exec docker-entrypoint.sh "$$@"', delay]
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
echo "Verified unchanged application image $app_image_id"
