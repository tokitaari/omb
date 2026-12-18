#!/usr/bin/env bash
# The VM test of the role omb_rhel in one command: docs/testing/rhel-vm.md, procedure 2.
# Run it on a RHEL 9, Rocky Linux 9 or AlmaLinux 9 VM from a checkout of a release tag. First
# install Ansible as your user:
#
#     python3.12 -m pip install ansible
#     sudo e2e/rhel-vm-test.sh
#
# The script uses the Ansible in ~/.local of the user who started sudo (PYTHONUSERBASE). If there
# is none, it uses an ansible-playbook on the PATH of root. It runs e2e/rhel-quadlet-e2e.sh with
# TARGET=local and CIS_SCAN=1 and writes the output to e2e-cis.log. It gives e2e-cis.log and
# cis-results/ to the user who started sudo. The exit code is the exit code of the end-to-end test.
# Tests: e2e/rhel/tests/test_vm_test_script.py (T-206).
set -uo pipefail

if [ "$(id -u)" != 0 ]; then
  exec sudo "$0" "$@"
fi
cd "$(dirname "$0")/.." || exit 1

user_base=
if [ -n "${SUDO_USER:-}" ]; then
  user_home=$(getent passwd "$SUDO_USER" | cut -d: -f6)
  if [ -x "$user_home/.local/bin/ansible-playbook" ]; then
    user_base="$user_home/.local"
  fi
fi
if [ -n "$user_base" ]; then
  export PYTHONUSERBASE="$user_base"
  PATH="$user_base/bin:$PATH"
elif ! command -v ansible-playbook >/dev/null; then
  echo "ERROR: Ansible is not installed. Install it as your user, then start this script again:" >&2
  echo "    python3.12 -m pip install ansible" >&2
  exit 1
fi

TARGET=local CIS_SCAN=1 e2e/rhel-quadlet-e2e.sh 2>&1 | tee e2e-cis.log
result=${PIPESTATUS[0]}

if [ -n "${SUDO_USER:-}" ]; then
  chown -R "$SUDO_USER" e2e-cis.log cis-results 2>/dev/null
fi
echo "Log: $PWD/e2e-cis.log"
exit "$result"
