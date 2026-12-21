#!/usr/bin/env bash
# Creates the DPCU loopback test setup in the local docker compose stack:
#
#   SMB shares   smb_to_DPCU1..3 and smb_from_DPCU1..3 (one share each, user omb)
#   IBM MQ       local queue ibm_to_DPCU1, alias queue ibm_from_DPCU1 -> ibm_to_DPCU1,
#                dead-letter queues ibm_dlq_to_DPCU1 and ibm_dlq_from_DPCU1
#   RabbitMQ     fanout exchange rabbit_to_DPCU2 bound to queue rabbit_from_DPCU2,
#                dead-letter queue rabbit_dlq_DPCU2, shared by both routes of the pair
#   Service Bus  topic asb_to_DPCU3 with subscription asb_from_DPCU3 and dead-letter queues
#                asb_dlq_to_DPCU3 and asb_dlq_from_DPCU3: the emulator cannot create entities at
#                runtime, so they come from dev/servicebus-emulator.json
#
# The routes are in config/loopback-test.yml. The script is idempotent: run it again after the
# containers were recreated (the Samba shares live only as long as the samba container).
# Development only: the credentials are those of docker-compose.yml. Runs with bash 3.2 (macOS).

# Started with zsh (the default shell on macOS) or sh instead of bash: run again with bash.
case "${ZSH_EVAL_CONTEXT:-}" in
    *file*) echo "run dev/loopback-setup.sh as a command, do not source it" >&2; return 2 ;;
esac
if [ -z "${BASH_VERSION:-}" ]; then
    exec bash "$0" "$@"
fi
set -Eeuo pipefail

usage() {
    cat <<'EOF'
Usage: dev/loopback-setup.sh [--dry-run] [--api URL] [--verify]

  (no option)  Create the SMB shares, IBM MQ queues and RabbitMQ objects of the loopback setup.
  --dry-run    Print what would be done; change nothing and need no running containers.
  --api URL    Also load config/loopback-test.yml into a bridge in database mode at URL
               (e.g. http://localhost:8080) with PUT /api/config. User and password from
               OMB_API_USER and OMB_API_PASSWORD (default: ada / ada-pass of config/dev-local.yml).
  --verify     After the setup, drop a test file into each smb_to_DPCUn share and wait until it
               arrives in smb_from_DPCUn (needs the running bridge). Exit code 1 if one does not.
  -h, --help   Show this help.
EOF
}

DRY_RUN=false
VERIFY=false
API_URL=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --dry-run) DRY_RUN=true ;;
        --verify) VERIFY=true ;;
        --api)
            [[ $# -ge 2 ]] || { echo "--api needs a URL" >&2; usage >&2; exit 2; }
            API_URL="${2%/}"
            shift
            ;;
        -h | --help) usage; exit 0 ;;
        \#*)
            echo "unknown option: $1" >&2
            echo "zsh passes a pasted # comment to the command: run the command without the comment," >&2
            echo "or enable comments in zsh with:" >&2
            echo >&2
            echo "    setopt interactivecomments" >&2
            echo >&2
            exit 2
            ;;
        *) echo "unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
    shift
done
if $DRY_RUN && $VERIFY; then
    echo "--verify cannot be combined with --dry-run" >&2
    exit 2
fi

cd "$(dirname "${BASH_SOURCE[0]}")/.."

PAIRS=(DPCU1 DPCU2 DPCU3)
SMB_USER=omb
SMB_PASSWORD=omb-secret                    # PASS of the samba service in docker-compose.yml
QMGR=QM1
MQ_APP_USER=app                            # MQ_APP_USER of the ibmmq service
RABBIT_API="${RABBITMQ_API:-http://localhost:15672/api}"
RABBIT_AUTH="omb:omb-secret"
SB_CONNECTION='Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;'
VERIFY_TIMEOUT="${VERIFY_TIMEOUT:-90}"

if $DRY_RUN; then
    echo "# dry run: nothing is changed"
fi

step() {
    echo
    echo "== $*"
}

# Runs a command inside a compose service, feeding it the given input; prints both in a dry run.
in_service() {
    local service="$1" input="$2"
    shift 2
    if $DRY_RUN; then
        echo "docker compose exec -T $service $*  <<EOF"
        printf '%s\n' "$input"
        echo "EOF"
    else
        printf '%s\n' "$input" | docker compose exec -T "$service" "$@"
    fi
}

# Calls the RabbitMQ management API: rabbit METHOD PATH [JSON].
rabbit() {
    local method="$1" path="$2" body="${3:-}"
    if $DRY_RUN; then
        echo "$method /api$path${body:+ $body}"
        return
    fi
    local status
    status=$(curl -sS -o /tmp/omb-loopback-rabbit.out -w '%{http_code}' -u "$RABBIT_AUTH" -X "$method" \
        -H 'content-type: application/json' ${body:+--data "$body"} "$RABBIT_API$path")
    if [[ "$status" != 2* ]]; then
        echo "RabbitMQ API $method $path failed with HTTP $status: $(cat /tmp/omb-loopback-rabbit.out)" >&2
        exit 1
    fi
    echo "$method /api$path -> HTTP $status"
}

require_services() {
    $DRY_RUN && return
    local running
    running=$(docker compose ps --status running --services)
    for service in "$@"; do
        if ! grep -qx "$service" <<<"$running"; then
            # Commands go on a line of their own and without quotes, so they can be copied as they are.
            echo "service $service is not running; start the stack with:" >&2
            echo >&2
            echo "    docker compose --profile servicebus up -d" >&2
            echo >&2
            exit 1
        fi
    done
}

# The samba image writes /etc/samba.conf some seconds after the container starts.
wait_for_samba_config() {
    if $DRY_RUN; then
        echo "wait for /etc/samba.conf in the samba container"
        return
    fi
    local _
    for _ in $(seq 1 60); do
        if docker compose exec -T samba test -f /etc/samba.conf 2>/dev/null; then
            return
        fi
        sleep 1
    done
    echo "the samba container has no /etc/samba.conf after 60 seconds" >&2
    exit 1
}

create_smb_shares() {
    step "Samba: shares smb_to_DPCUn and smb_from_DPCUn"
    wait_for_samba_config
    local script="set -e"$'\n'
    for pair in "${PAIRS[@]}"; do
        for share in "smb_to_$pair" "smb_from_$pair"; do
            # /etc/samba.conf links to the configuration that smbd runs with. The script writes each
            # share again, so a share of an older run gets the current settings. The global settings
            # of the image use fruit and streams_xattr, which need extended attributes. A folder of
            # Docker Desktop on macOS does not always have them, and Samba then refuses new files
            # with STATUS_NOT_SUPPORTED. The shares turn these features off.
            script+="mkdir -p /loopback/$share
chown $SMB_USER:smb /loopback/$share
chmod 0770 /loopback/$share
awk -v s='[$share]' '/^\\[/ { skip = (\$0 == s) } !skip' /etc/samba.conf > /tmp/samba.conf.new
cat /tmp/samba.conf.new > /etc/samba.conf
cat >> /etc/samba.conf <<'SHARE'
[$share]
    path = /loopback/$share
    browseable = yes
    writable = yes
    read only = no
    force user = $SMB_USER
    force group = smb
    vfs objects =
    ea support = no
    store dos attributes = no
SHARE
"
        done
    done
    # smbd of the image reads /etc/samba.conf, not /etc/samba/smb.conf.
    script+="smbcontrol --configfile=/etc/samba.conf smbd reload-config"
    in_service samba "$script" sh
    if ! $DRY_RUN; then
        # smbd needs a moment to load the new shares.
        for _ in $(seq 1 10); do
            if docker compose exec -T samba smbclient -L localhost -U "$SMB_USER%$SMB_PASSWORD" -m SMB3 2>/dev/null \
                    | grep -q "smb_from_${PAIRS[${#PAIRS[@]}-1]}"; then
                echo "6 shares available"
                return
            fi
            sleep 1
        done
        echo "Samba does not list the new shares" >&2
        exit 1
    fi
}

# The queue manager starts some time after the container. Before, runmqsc fails with AMQ8146E.
wait_for_queue_manager() {
    if $DRY_RUN; then
        echo "wait for queue manager $QMGR"
        return
    fi
    local _
    for _ in $(seq 1 120); do
        if docker compose exec -T ibmmq dspmq -m "$QMGR" 2>/dev/null | grep -q "STATUS(Running)"; then
            return
        fi
        sleep 1
    done
    echo "IBM MQ queue manager $QMGR does not run after 120 seconds" >&2
    exit 1
}

create_ibm_mq_objects() {
    step "IBM MQ: ibm_to_DPCU1, alias ibm_from_DPCU1 and dead-letter queues"
    wait_for_queue_manager
    local mqsc="" queue
    mqsc+="DEFINE QLOCAL('ibm_to_DPCU1') DEFPSIST(YES) REPLACE"$'\n'
    mqsc+="DEFINE QALIAS('ibm_from_DPCU1') TARGET('ibm_to_DPCU1') DEFPSIST(YES) REPLACE"$'\n'
    mqsc+="DEFINE QLOCAL('ibm_dlq_to_DPCU1') DEFPSIST(YES) REPLACE"$'\n'
    mqsc+="DEFINE QLOCAL('ibm_dlq_from_DPCU1') DEFPSIST(YES) REPLACE"$'\n'
    # The developer image grants its app user (MQ_APP_USER) access only to DEV.** queues.
    for queue in ibm_to_DPCU1 ibm_from_DPCU1 ibm_dlq_to_DPCU1 ibm_dlq_from_DPCU1; do
        mqsc+="SET AUTHREC PROFILE('$queue') OBJTYPE(QUEUE) PRINCIPAL('$MQ_APP_USER') AUTHADD(BROWSE,GET,INQ,PUT)"$'\n'
    done
    if $DRY_RUN; then
        in_service ibmmq "$mqsc" runmqsc "$QMGR"
        return
    fi
    local output
    output=$(in_service ibmmq "$mqsc" runmqsc "$QMGR") || {
        echo "$output" >&2
        echo "runmqsc reported errors" >&2
        exit 1
    }
    grep -E "AMQ[0-9]+[IE]?:|commands? (read|have)" <<<"$output" || true
}

# The management API answers some seconds after the container reports healthy.
wait_for_rabbit_api() {
    if $DRY_RUN; then
        echo "wait for GET /api/overview"
        return
    fi
    local _
    for _ in $(seq 1 60); do
        if [[ "$(curl -s -o /dev/null -w '%{http_code}' -u "$RABBIT_AUTH" "$RABBIT_API/overview" || true)" == 200 ]]; then
            return
        fi
        sleep 1
    done
    echo "RabbitMQ management API $RABBIT_API does not answer" >&2
    exit 1
}

create_rabbitmq_objects() {
    step "RabbitMQ: exchange rabbit_to_DPCU2 -> queue rabbit_from_DPCU2, shared dead-letter queue"
    local queue
    wait_for_rabbit_api
    for queue in rabbit_from_DPCU2 rabbit_dlq_DPCU2; do
        rabbit PUT "/queues/%2F/$queue" '{"durable":true}'
    done
    rabbit PUT "/exchanges/%2F/rabbit_to_DPCU2" '{"type":"fanout","durable":true}'
    # A binding that exists already is not duplicated.
    rabbit POST "/bindings/%2F/e/rabbit_to_DPCU2/q/rabbit_from_DPCU2" '{"routing_key":""}'
}

check_service_bus() {
    step "Service Bus emulator: topic asb_to_DPCU3, subscription asb_from_DPCU3, dead-letter queues"
    local entity
    for entity in asb_to_DPCU3 asb_from_DPCU3 asb_dlq_to_DPCU3 asb_dlq_from_DPCU3; do
        if ! grep -q "\"Name\": \"$entity\"" dev/servicebus-emulator.json; then
            echo "dev/servicebus-emulator.json does not define $entity" >&2
            exit 1
        fi
    done
    echo "defined in dev/servicebus-emulator.json (restart the servicebus service after changing it)"
}

load_config_through_api() {
    step "Bridge: PUT $API_URL/api/config with config/loopback-test.yml"
    local user="${OMB_API_USER:-ada}" password="${OMB_API_PASSWORD:-ada-pass}"
    if $DRY_RUN; then
        echo "PUT $API_URL/api/config?comment=loopback-setup (user $user)"
        return
    fi
    local status
    status=$(curl -sS -o /tmp/omb-loopback-api.out -w '%{http_code}' -u "$user:$password" -X PUT \
        -H 'content-type: application/yaml' --data-binary @config/loopback-test.yml \
        "$API_URL/api/config?comment=loopback-setup")
    if [[ "$status" != 200 ]]; then
        echo "PUT /api/config failed with HTTP $status: $(cat /tmp/omb-loopback-api.out)" >&2
        exit 1
    fi
    echo "applied: $(cat /tmp/omb-loopback-api.out)"
}

# Puts one file for each pair into smb_to_DPCUn and waits until a file with the same content is in
# smb_from_DPCUn. The file name can change on the way, so the check compares the content.
verify_loopback() {
    step "Verify: smb_to_DPCUn -> smb_from_DPCUn"
    # Indexed arrays only: macOS ships bash 3.2, which has no associative arrays.
    local i pair token failed=0 run="$(date +%s)-$$"
    local tokens=()
    for i in "${!PAIRS[@]}"; do
        pair=${PAIRS[$i]}
        token="loopback-$pair-$run"
        tokens[$i]=$token
        docker compose exec -T samba sh -c "printf '%s\n' '$token' > /tmp/$token.txt && \
            smbclient //localhost/smb_to_$pair -U '$SMB_USER%$SMB_PASSWORD' -m SMB3 \
                -c 'put /tmp/$token.txt $token.txt' 2>/dev/null >/dev/null && rm /tmp/$token.txt"
        echo "sent $token.txt to smb_to_$pair"
    done
    for i in "${!PAIRS[@]}"; do
        pair=${PAIRS[$i]}
        token=${tokens[$i]}
        local deadline=$((SECONDS + VERIFY_TIMEOUT)) found=""
        while ((SECONDS < deadline)); do
            found=$(docker compose exec -T samba sh -c "grep -rlxF '$token' /loopback/smb_from_$pair 2>/dev/null" || true)
            [[ -n "$found" ]] && break
            sleep 1
        done
        if [[ -n "$found" ]]; then
            echo "PASS $pair: arrived in smb_from_$pair as ${found#/loopback/smb_from_$pair/}"
        else
            echo "FAIL $pair: nothing arrived in smb_from_$pair within ${VERIFY_TIMEOUT}s" >&2
            failed=1
        fi
    done
    return $failed
}

require_services samba ibmmq rabbitmq
create_smb_shares
create_ibm_mq_objects
create_rabbitmq_objects
check_service_bus
if [[ -n "$API_URL" ]]; then
    load_config_through_api
fi

step "Done"
cat <<EOF
Start the bridge with the loopback routes (file mode):

  export OMB_LOOPBACK_SMB_PASSWORD='$SMB_PASSWORD'
  export OMB_LOOPBACK_SB_CONNECTION='$SB_CONNECTION'
  SPRING_CONFIG_ADDITIONALLOCATION=file:config/loopback-test.yml,file:config/dev-local.yml \\
    java -jar target/omb-*.jar

then check the loopback with: dev/loopback-setup.sh --verify
EOF

if $VERIFY; then
    verify_loopback
fi
