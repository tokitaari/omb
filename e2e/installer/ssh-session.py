"""Runs check, install, a run with questions, and status over SSH in a terminal, for e2e/installer-e2e.sh.

With the word delete-data in the place of the answer file, it runs only uninstall --delete-data.

Usage: ssh-session.py <omb-install> <host> <answer file> <sudo password>
"""
import os
import pty
import re
import select
import sys
import time

program, host, answers, sudo_password = sys.argv[1:]
TARGET = ["--host", host, "--user", "admin"]


def session(args, replies, timeout=600):
    """Runs the installer in a terminal. replies: (text of the prompt, answer), in this order."""
    print("\n$ omb-install " + " ".join(args), flush=True)
    pid, terminal = pty.fork()
    if pid == 0:
        os.execv(program, [program] + args)
    output, position, replies, end = "", 0, list(replies), time.time() + timeout
    while time.time() < end:
        if not select.select([terminal], [], [], 1)[0]:
            continue
        try:
            data = os.read(terminal, 65536).decode(errors="replace")
        except OSError:
            break
        if not data:
            break
        output += data
        sys.stdout.write(data)
        sys.stdout.flush()
        while replies:
            match = re.search(replies[0][0], output[position:])
            if not match:
                break
            position += match.end()
            os.write(terminal, (replies.pop(0)[1] + "\n").encode())
    else:
        sys.exit("no end after %d s" % timeout)
    code = os.waitstatus_to_exitcode(os.waitpid(pid, 0)[1])
    if replies:
        sys.exit("no prompt %r" % replies[0][0])
    if code != 0:
        sys.exit("exit code %d" % code)
    if sudo_password in output:
        sys.exit("the sudo password is visible")
    return output


SUDO = (r"(\[sudo\] password for admin|Password of sudo on admin@\S+): ?$", sudo_password)
if answers == "delete-data":
    session(["uninstall", "--delete-data"] + TARGET,
            [SUDO, (r"Continue\? \[y/N\]: $", "y"), (r"type \"\S*delete\S*\" and push Enter: $", "delete")])
    sys.exit()
session(["check"] + TARGET, [SUDO])
session(["install"] + TARGET + ["--answers", answers, "--yes"], [SUDO])
# The questions with all current answers. sudo asks again, because each run has a new terminal.
session(["install"] + TARGET,
        [SUDO] + [(prompt, "") for prompt in (
            r"RabbitMQ\? \[Y/n\]: $", r"Host \[.*: $", r"Port \[.*: $", r"Virtual host \[.*: $", r"User \[.*: $",
            r"IBM MQ\? \[y/N\]: $", r"Variables.*: $", r"HTTPS only.* \[Y/n\]: $", r"Port \[8443\]: $",
            r"Certificate file .*keep your certificate.*: $", r"administrator \[ops\]: $", r"More users.*: $",
            r"Branding folder \[.*: $",
            r"RabbitMQ password \[keep.*: $", r"web UI user ops \[keep.*: $")] + [(r"Continue\? \[y/N\]: $", "y")])
session(["status"] + TARGET, [SUDO])
