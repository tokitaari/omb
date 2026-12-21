#!/usr/bin/env bash
# The broker host part of the test scenario installer dev/testlab/testlab.py. It runs in a checkout
# of the repository on the broker host: the Mac with Docker Desktop, or a Linux VM with Docker.
# The installer starts it over SSH or on this computer. See docs/testing/testlab.md.
#
# Usage: dev/testlab/brokers.sh <command>
#   up [--keycloak]
#            start the brokers and Samba (and Keycloak), create the shares, queues and exchanges
#   clean    delete all files in the shares, all messages in the queues and the Service Bus entities
#   verify   send one file through each pair and wait until it comes back, then delete it
#   down     delete the files, stop and remove the containers and their volumes
#   run [--background] <load test options> [--plan <timetable options>] [--api <API load options>]
#            start dev/loadtest/loadtest.py; with --plan, first make a timetable with dev/loadtest/faultplan.py;
#            with --api, also start dev/loadtest/apiload.py when the traffic begins
#
# With OMB_TESTLAB_DRY_RUN=1, the script prints the commands and does not run them.
# Runs with the bash 3.2 of macOS.
set -Eeuo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

DRY_RUN="${OMB_TESTLAB_DRY_RUN:-0}"
COMPOSE=(docker compose -f docker-compose.yml -f dev/loadtest/compose.loadtest.yml --profile servicebus)
RABBIT_API="${RABBITMQ_API:-http://localhost:15672/api}"
RABBIT_AUTH="omb:omb-secret"
QMGR=QM1
IBM_QUEUES=(ibm_to_DPCU1 ibm_dlq_to_DPCU1 ibm_dlq_from_DPCU1)
RABBIT_QUEUES=(rabbit_from_DPCU2 rabbit_dlq_DPCU2)
# The content of a check file of dev/loopback-setup.sh --verify.
VERIFY_FILE='loopback-DPCU[0-9]+-[0-9]+-[0-9]+'

x() {
    if [ "$DRY_RUN" = 1 ]; then
        echo "+ $*"
    else
        "$@"
    fi
}

step() {
    echo "-- $*"
}

compose_up() {
    step "start the containers"
    x "${COMPOSE[@]}" "$@" up -d
}

cmd_up() {
    if [ "${1:-}" = "--keycloak" ]; then
        compose_up --profile keycloak
    else
        compose_up
    fi
    step "create the shares, queues and exchanges"
    x dev/loopback-setup.sh
}

cmd_clean() {
    compose_up
    step "delete the files in all shares, also in .done"
    x "${COMPOSE[@]}" exec -T samba sh -c 'find /loopback -mindepth 2 -delete'
    step "delete the messages in the IBM MQ queues"
    local mqsc="" queue
    for queue in "${IBM_QUEUES[@]}"; do
        # shellcheck disable=SC2089
        mqsc+="CLEAR QLOCAL('$queue')"$'\n'
    done
    if [ "$DRY_RUN" = 1 ]; then
        echo "+ ${COMPOSE[*]} exec -T ibmmq runmqsc $QMGR <<< ${mqsc//$'\n'/ }"
    else
        wait_for_queue_manager
        # A queue that does not exist yet gives an error. The next "up" creates it.
        printf '%s' "$mqsc" | "${COMPOSE[@]}" exec -T ibmmq runmqsc "$QMGR" | grep -E "^AMQ" || true
    fi
    step "delete the messages in the RabbitMQ queues"
    for queue in "${RABBIT_QUEUES[@]}"; do
        if [ "$DRY_RUN" = 1 ]; then
            echo "+ DELETE $RABBIT_API/queues/%2F/$queue/contents"
        else
            wait_for_rabbit_api
            curl -sS -o /dev/null -u "$RABBIT_AUTH" -X DELETE "$RABBIT_API/queues/%2F/$queue/contents" || true
        fi
    done
    step "start the Service Bus emulator again with empty entities"
    # The emulator keeps its messages in the SQL Server container. That container has no volume.
    x "${COMPOSE[@]}" up -d --force-recreate servicebus-sql servicebus
}

cmd_verify() {
    step "send one file through each pair"
    local result=0
    VERIFY_TIMEOUT="${VERIFY_TIMEOUT:-240}" x dev/loopback-setup.sh --verify || result=$?
    step "delete the check files in the target shares and in .done of the source shares"
    x "${COMPOSE[@]}" exec -T samba sh -c \
        "find /loopback -type f | xargs -r grep -lxE '$VERIFY_FILE' | xargs -r rm -f"
    return $result
}

cmd_down() {
    if [ "$DRY_RUN" = 1 ] || "${COMPOSE[@]}" ps --status running --services 2>/dev/null | grep -qx samba; then
        step "delete the files in all shares"
        x "${COMPOSE[@]}" exec -T samba sh -c 'find /loopback -mindepth 1 -delete'
    fi
    step "stop and remove the containers and their volumes"
    x "${COMPOSE[@]}" --profile keycloak down -v
}

cmd_run() {
    local background=0 name="run" load=() plan=() api=() in_plan=0 in_api=0 all=()
    while [ $# -gt 0 ]; do
        [ "$1" = "--background" ] || all+=("$1")
        if [ "$1" = "--api" ]; then
            in_api=1
            in_plan=0
        elif [ "$in_api" = 1 ]; then
            api+=("$1")
        elif [ "$in_plan" = 1 ]; then
            plan+=("$1")
        elif [ "$1" = "--background" ]; then
            background=1
        elif [ "$1" = "--plan" ]; then
            in_plan=1
        else
            if [ "$1" = "--name" ]; then
                name="$2"
            fi
            load+=("$1")
        fi
        shift
    done
    if [ "${#load[@]}" = 0 ] || { [ "$in_plan" = 1 ] && [ "${#plan[@]}" = 0 ]; }; then
        echo "run needs load test options, and after --plan the timetable options" >&2
        exit 2
    fi
    mkdir -p target/testlab
    local log="target/testlab/$name.log"
    if [ "$in_api" = 1 ] && [ "$background" = 1 ]; then
        # The whole run, with the wait for the traffic, continues in the background.
        step "start the run in the background, log target/testlab/$name-run.log"
        if [ "$DRY_RUN" = 1 ]; then
            echo "+ nohup bash dev/testlab/brokers.sh run ${all[*]} > target/testlab/$name-run.log 2>&1 &"
            return
        fi
        nohup bash dev/testlab/brokers.sh run "${all[@]}" > "target/testlab/$name-run.log" 2>&1 < /dev/null &
        echo "process $!. The results go into target/loadtest/$name-<date>-<time>/ in $PWD"
        return
    fi
    if [ "${#plan[@]}" -gt 0 ]; then
        local plan_file="target/testlab/$name-plan.txt"
        step "timetable $plan_file"
        if [ "$DRY_RUN" = 1 ]; then
            echo "+ python3 dev/loadtest/faultplan.py ${plan[*]} > $plan_file"
        else
            python3 dev/loadtest/faultplan.py "${plan[@]}" > "$plan_file"
            cat "$plan_file"
        fi
        load+=(--failures "$plan_file")
    fi
    local cmd=(python3 dev/loadtest/loadtest.py "${load[@]}")
    if [ "$in_api" = 1 ]; then
        run_with_api "$name" "$log" "${cmd[@]}" -- "${api[@]}"
        return
    fi
    if [ "$background" = 1 ]; then
        step "start the load test in the background, log $log"
        if [ "$DRY_RUN" = 1 ]; then
            echo "+ nohup ${cmd[*]} > $log 2>&1 &"
            return
        fi
        nohup "${cmd[@]}" > "$log" 2>&1 < /dev/null &
        echo "process $!. The results go into target/loadtest/$name-<date>-<time>/ in $PWD"
    else
        # caffeinate keeps a Mac awake during the run.
        if command -v caffeinate > /dev/null; then
            cmd=(caffeinate -dimsu "${cmd[@]}")
        fi
        step "start the load test"
        x "${cmd[@]}"
    fi
}

# Starts the load test, waits until its traffic begins, then runs the API load next to it.
run_with_api() {
    local name="$1" log="$2" cmd=() api=()
    shift 2
    while [ "$1" != "--" ]; do
        cmd+=("$1")
        shift
    done
    shift
    api=("$@")
    step "start the load test, log $log"
    if [ "$DRY_RUN" = 1 ]; then
        echo "+ ${cmd[*]} > $log 2>&1 &"
        echo "-- wait for traffic-begin in $log"
        echo "+ python3 dev/loadtest/apiload.py ${api[*]} --out target/testlab/$name-requests"
        return
    fi
    "${cmd[@]}" > "$log" 2>&1 < /dev/null &
    local pid=$! _
    step "wait for traffic-begin in $log"
    for _ in $(seq 1 600); do
        grep -q traffic-begin "$log" 2>/dev/null && break
        kill -0 "$pid" 2>/dev/null || { cat "$log" >&2; echo "the load test stopped before the traffic began" >&2; exit 1; }
        sleep 1
    done
    step "start the API load"
    local api_result=0 load_result=0
    python3 dev/loadtest/apiload.py "${api[@]}" --out "target/testlab/$name-requests" || api_result=$?
    step "wait for the end of the load test"
    wait "$pid" || load_result=$?
    tail -5 "$log"
    [ "$load_result" = 0 ] && [ "$api_result" = 0 ]
}

# The queue manager starts some time after the container. Before, runmqsc fails with AMQ8146E.
wait_for_queue_manager() {
    local _
    for _ in $(seq 1 120); do
        if "${COMPOSE[@]}" exec -T ibmmq dspmq -m "$QMGR" 2>/dev/null | grep -q "STATUS(Running)"; then
            return
        fi
        sleep 1
    done
    echo "IBM MQ queue manager $QMGR does not run after 120 seconds" >&2
    exit 1
}

wait_for_rabbit_api() {
    local _
    for _ in $(seq 1 60); do
        if [ "$(curl -s -o /dev/null -w '%{http_code}' -u "$RABBIT_AUTH" "$RABBIT_API/overview" || true)" = 200 ]; then
            return
        fi
        sleep 1
    done
    echo "RabbitMQ management API $RABBIT_API does not answer" >&2
    exit 1
}

# bash reads a script while it runs. The commands are in a function, and the last line calls it
# and exits. Thus a change of this file during a long run has no effect on the run.
main() {
    local command="${1:-}"
    [ $# -gt 0 ] && shift
    case "$command" in
        up) cmd_up "$@" ;;
        clean) cmd_clean ;;
        verify) cmd_verify ;;
        down) cmd_down ;;
        run) cmd_run "$@" ;;
        *)
            sed -n '6,14p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//' >&2
            exit 2
            ;;
    esac
}

main "$@"; exit $?
