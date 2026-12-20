"""Tests of the network fault helper dev/netfault/omb-netfault.sh (T-233 and T-234).

The dry-run tests check the tc, ip and nft commands that the helper makes. They need only bash.
The live tests make real faults in a network namespace. They run only as root with
OMB_NETFAULT_LIVE=1, for example in a privileged Rocky Linux 9 container (see
docs/testing/network-fault-test.md).
Run with: python3 -m unittest discover -s dev/netfault/tests
"""
import os
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest

SCRIPT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "omb-netfault.sh"))


def run(*args, env=None, check=True):
    result = subprocess.run(["bash", SCRIPT] + list(args), env=env, capture_output=True, text=True, timeout=60)
    if check and result.returncode != 0:
        raise AssertionError("exit %d: %s%s" % (result.returncode, result.stdout, result.stderr))
    return result


class DryRunTest(unittest.TestCase):
    """T-233: the helper makes the correct tc, ip and nft commands for each fault and link."""

    def setUp(self):
        self.state = tempfile.mkdtemp()
        self.env = dict(os.environ, OMB_NETFAULT_DRY_RUN="1", OMB_NETFAULT_STATE=self.state,
                        OMB_NETFAULT_CONF="/nonexistent", OMB_NETFAULT_HOST="192.168.64.1",
                        OMB_NETFAULT_IFACE="enp0s1",
                        OMB_NETFAULT_LINKS="ibmmq:1414 rabbitmq:5672 servicebus:5673 samba:1445")

    def tearDown(self):
        shutil.rmtree(self.state)

    def lines(self, *args):
        return [l[2:] for l in run(*args, env=self.env).stdout.splitlines() if l.startswith("+ ")]

    def test_setup_makes_one_class_per_link_in_both_directions(self):
        cmds = self.lines("setup")
        self.assertIn("ip link add ombifb0 type ifb", cmds)
        self.assertIn("tc qdisc replace dev enp0s1 root handle 1: htb default 1", cmds)
        self.assertIn("tc qdisc replace dev ombifb0 root handle 1: htb default 1", cmds)
        # Only the packets from the broker host go through the ingress device.
        self.assertIn("tc filter add dev enp0s1 parent ffff: protocol ip prio 1 u32 match ip src 192.168.64.1/32 "
                      "action mirred egress redirect dev ombifb0", cmds)
        # Link 2 (rabbitmq, port 5672): class 1:12 and netem handle 120: on both devices.
        for dev in ("enp0s1", "ombifb0"):
            self.assertIn("tc class add dev %s parent 1: classid 1:12 htb rate 10gbit quantum 60000" % dev, cmds)
            self.assertIn("tc qdisc add dev %s parent 1:12 handle 120: netem" % dev, cmds)
        self.assertIn("tc filter add dev enp0s1 parent 1: protocol ip prio 1 u32 match ip dst 192.168.64.1/32 "
                      "match ip dport 5672 0xffff flowid 1:12", cmds)
        self.assertIn("tc filter add dev ombifb0 parent 1: protocol ip prio 1 u32 match ip src 192.168.64.1/32 "
                      "match ip sport 5672 0xffff flowid 1:12", cmds)
        self.assertTrue(any(c.startswith("nft -f") for c in cmds), cmds)

    def test_setup_table_has_a_chain_per_link_and_no_rule_for_ssh(self):
        out = run("setup", env=self.env).stdout
        for chain in ("link_ibmmq", "link_rabbitmq", "link_servicebus", "link_samba"):
            self.assertIn("chain %s" % chain, out)
        for hook in ("input", "output", "forward"):
            self.assertIn("type filter hook %s priority -5" % hook, out)
        # The table has no rule of its own: SSH and all other traffic pass until a fault adds a rule.
        self.assertNotIn("drop", out)
        self.assertNotIn("reject", out)

    def test_setup_runs_only_once(self):
        self.lines("setup")
        self.assertNotIn("ip link add ombifb0 type ifb", self.lines("apply", "rabbitmq", "delay", "60", "delay=250ms"))

    def test_delay_changes_only_the_outgoing_netem_of_the_link(self):
        cmds = self.lines("apply", "rabbitmq", "delay", "300", "delay=250ms", "jitter=50ms")
        self.assertIn("tc qdisc change dev enp0s1 parent 1:12 handle 120: netem delay 250ms 50ms", cmds)
        self.assertIn("tc qdisc change dev ombifb0 parent 1:12 handle 120: netem", cmds)

    def test_loss_and_rate_act_in_both_directions(self):
        cmds = self.lines("apply", "ibmmq", "loss", "120", "loss=5%")
        self.assertIn("tc qdisc change dev enp0s1 parent 1:11 handle 110: netem loss 5%", cmds)
        self.assertIn("tc qdisc change dev ombifb0 parent 1:11 handle 110: netem loss 5%", cmds)
        cmds = self.lines("apply", "samba", "rate", "600", "rate=512kbit")
        self.assertIn("tc qdisc change dev enp0s1 parent 1:14 handle 140: netem rate 512kbit", cmds)
        self.assertIn("tc qdisc change dev ombifb0 parent 1:14 handle 140: netem rate 512kbit", cmds)

    def test_cut_drops_both_directions_of_the_link(self):
        cmds = self.lines("apply", "servicebus", "cut", "600")
        self.assertIn("nft add rule inet omb_netfault link_servicebus ip daddr 192.168.64.1 tcp dport 5673 drop", cmds)
        self.assertIn("nft add rule inet omb_netfault link_servicebus ip saddr 192.168.64.1 tcp sport 5673 drop", cmds)

    def test_reject_sends_tcp_resets(self):
        cmds = self.lines("apply", "rabbitmq", "reject", "60")
        self.assertIn("nft add rule inet omb_netfault link_rabbitmq ip daddr 192.168.64.1 tcp dport 5672 "
                      "reject with tcp reset", cmds)
        self.assertIn("nft add rule inet omb_netfault link_rabbitmq ip saddr 192.168.64.1 tcp sport 5672 "
                      "tcp flags & rst == 0 reject with tcp reset", cmds)

    def test_flap_starts_a_loop_in_the_background(self):
        cmds = self.lines("apply", "samba", "flap", "300", "down=10s", "up=30s")
        self.assertTrue(any(c.startswith("spawn omb-netfault-flap-samba 0 ") and c.endswith("_flap samba 10 30")
                            for c in cmds), cmds)

    def test_systemd_jobs_get_all_settings_and_start_the_script_with_bash(self):
        """T-246: a transient unit does not get the environment of the caller. Bash starts the script,
        because SELinux can stop systemd from running a script in a home directory."""
        env = dict(self.env, OMB_NETFAULT_SYSTEMD="1", OMB_NETFAULT_GRACE="5")
        out = run("apply", "rabbitmq", "flap", "60", "down=2s", "up=3s", env=env).stdout
        line = next(l for l in out.splitlines() if l.startswith("+ systemd-run") and "flap-rabbitmq" in l)
        for setting in ("OMB_NETFAULT_HOST=192.168.64.1", "OMB_NETFAULT_IFACE=enp0s1", "OMB_NETFAULT_GRACE=5",
                        "OMB_NETFAULT_CONF=/nonexistent", "OMB_NETFAULT_STATE=" + self.state,
                        "OMB_NETFAULT_LINKS=ibmmq:1414 rabbitmq:5672 servicebus:5673 samba:1445"):
            self.assertIn("--setenv=" + setting, line)
        self.assertNotIn("OMB_NETFAULT_DRY_RUN", line)
        self.assertIn(" /bin/bash %s _flap rabbitmq 2 3" % SCRIPT, line)
        clear = next(l for l in out.splitlines() if l.startswith("+ systemd-run") and "clear-rabbitmq" in l)
        self.assertIn("--on-active=65s", clear)
        self.assertIn(" /bin/bash %s clear rabbitmq" % SCRIPT, clear)

    def test_each_fault_has_an_automatic_clear_after_its_length_and_a_grace_time(self):
        cmds = self.lines("apply", "rabbitmq", "cut", "600")
        self.assertTrue(any(c.startswith("spawn omb-netfault-clear-rabbitmq 660 ") and c.endswith("clear rabbitmq")
                            for c in cmds), cmds)
        env = dict(self.env, OMB_NETFAULT_GRACE="5")
        out = run("apply", "rabbitmq", "cut", "10", env=env).stdout
        self.assertIn("spawn omb-netfault-clear-rabbitmq 15 ", out)

    def test_a_new_fault_replaces_the_old_fault_of_the_link(self):
        self.lines("apply", "rabbitmq", "cut", "600")
        cmds = self.lines("apply", "rabbitmq", "delay", "60", "delay=100ms")
        self.assertIn("nft flush chain inet omb_netfault link_rabbitmq", cmds)
        self.assertLess(cmds.index("nft flush chain inet omb_netfault link_rabbitmq"),
                        cmds.index("tc qdisc change dev enp0s1 parent 1:12 handle 120: netem delay 100ms"))

    def test_all_applies_the_fault_to_each_link(self):
        cmds = self.lines("apply", "all", "cut", "60")
        for name, port in (("ibmmq", 1414), ("rabbitmq", 5672), ("servicebus", 5673), ("samba", 1445)):
            self.assertIn("nft add rule inet omb_netfault link_%s ip daddr 192.168.64.1 tcp dport %d drop"
                          % (name, port), cmds)

    def test_clear_removes_the_fault_and_stops_the_background_jobs(self):
        self.lines("apply", "samba", "flap", "300", "down=10s", "up=30s")
        cmds = self.lines("clear", "samba")
        self.assertIn("unspawn omb-netfault-flap-samba", cmds)
        self.assertIn("nft flush chain inet omb_netfault link_samba", cmds)
        self.assertIn("tc qdisc change dev enp0s1 parent 1:14 handle 140: netem", cmds)
        self.assertIn("tc qdisc change dev ombifb0 parent 1:14 handle 140: netem", cmds)
        # The timer that called the clear is stopped as the last step.
        self.assertEqual("unspawn omb-netfault-clear-samba", cmds[-1])

    def test_status_shows_the_active_faults(self):
        self.lines("apply", "rabbitmq", "delay", "300", "delay=250ms")
        out = run("status", env=self.env).stdout
        self.assertIn("rabbitmq: delay 300 s delay=250ms", out)
        self.lines("clear", "rabbitmq")
        self.assertNotIn("rabbitmq: delay", run("status", env=self.env).stdout)

    def test_check_says_if_netem_works(self):
        self.assertEqual("netem: ok", run("check", env=self.env).stdout.strip().splitlines()[-1])

    def test_teardown_removes_everything(self):
        self.lines("setup")
        cmds = self.lines("teardown")
        self.assertIn("tc qdisc del dev enp0s1 root", cmds)
        self.assertIn("tc qdisc del dev enp0s1 ingress", cmds)
        self.assertIn("ip link del ombifb0", cmds)
        self.assertIn("nft delete table inet omb_netfault", cmds)

    def test_wrong_input_is_refused(self):
        for args, message in ((["apply", "kafka", "cut", "60"], "unknown link"),
                              (["apply", "rabbitmq", "melt", "60"], "unknown fault"),
                              (["apply", "rabbitmq", "cut", "ten"], "seconds"),
                              (["apply", "rabbitmq", "delay", "60", "delay=fast"], "delay"),
                              (["apply", "rabbitmq", "loss", "60", "loss=200%"], "loss"),
                              (["apply", "rabbitmq", "rate", "60", "rate=1gb"], "rate"),
                              (["apply", "rabbitmq", "flap", "60", "down=0s", "up=10s"], "down"),
                              (["apply", "rabbitmq", "delay", "60"], "delay"),
                              (["dance"], "usage")):
            result = run(*args, env=self.env, check=False)
            self.assertEqual(2, result.returncode, args)
            self.assertIn(message, result.stderr, args)

    def test_configuration_file_sets_host_and_links(self):
        conf = os.path.join(self.state, "netfault.conf")
        with open(conf, "w") as f:
            f.write('OMB_NETFAULT_HOST=10.0.0.9\nOMB_NETFAULT_LINKS="mq:1414"\n')
        env = {k: v for k, v in self.env.items() if k not in ("OMB_NETFAULT_HOST", "OMB_NETFAULT_LINKS")}
        env["OMB_NETFAULT_CONF"] = conf
        out = run("apply", "mq", "cut", "60", env=env).stdout
        self.assertIn("nft add rule inet omb_netfault link_mq ip daddr 10.0.0.9 tcp dport 1414 drop", out)


@unittest.skipUnless(os.environ.get("OMB_NETFAULT_LIVE") == "1" and hasattr(os, "geteuid") and os.geteuid() == 0,
                     "live test: needs root and OMB_NETFAULT_LIVE=1")
class LiveTest(unittest.TestCase):
    """T-234: real faults block, slow down and restore a TCP link to a server in a network namespace."""

    NS, HOST, LOCAL, PORT, OTHER = "ombnfpeer", "10.99.0.2", "10.99.0.1", 5672, 5680

    @classmethod
    def setUpClass(cls):
        sh = lambda cmd: subprocess.run(cmd, shell=True, check=True)  # noqa: E731
        subprocess.run("ip netns del %s; ip link del ombnf0" % cls.NS, shell=True, capture_output=True)
        sh("ip netns add %s" % cls.NS)
        sh("ip link add ombnf0 type veth peer name ombnf1")
        sh("ip link set ombnf1 netns %s" % cls.NS)
        sh("ip addr add %s/24 dev ombnf0 && ip link set ombnf0 up" % cls.LOCAL)
        sh("ip netns exec %s sh -c 'ip addr add %s/24 dev ombnf1 && ip link set ombnf1 up && ip link set lo up'"
           % (cls.NS, cls.HOST))
        cls.servers = [subprocess.Popen(["ip", "netns", "exec", cls.NS, "python3", "-c", ECHO_SERVER, str(port)])
                       for port in (cls.PORT, cls.OTHER)]
        time.sleep(1)
        cls.state = tempfile.mkdtemp()
        cls.env = dict(os.environ, OMB_NETFAULT_STATE=cls.state, OMB_NETFAULT_CONF="/nonexistent",
                       OMB_NETFAULT_HOST=cls.HOST, OMB_NETFAULT_IFACE="ombnf0", OMB_NETFAULT_GRACE="2",
                       OMB_NETFAULT_LINKS="rabbitmq:%d other:%d" % (cls.PORT, cls.OTHER))

    @classmethod
    def tearDownClass(cls):
        run("teardown", env=cls.env, check=False)
        for s in cls.servers:
            s.kill()
            s.wait()
        subprocess.run("ip netns del %s; ip link del ombnf0" % cls.NS, shell=True, capture_output=True)
        shutil.rmtree(cls.state)

    def tearDown(self):
        run("clear", "all", env=self.env)

    def need_netem(self):
        if run("check", env=self.env, check=False).returncode != 0:
            self.skipTest("the kernel has no netem (sch_netem)")

    def echo(self, port=None, timeout=3.0):
        """Round trip time of one echo in seconds; an exception when the link does not work."""
        with socket.create_connection((self.HOST, port or self.PORT), timeout=timeout) as s:
            start = time.monotonic()
            s.sendall(b"ping\n")
            data = s.recv(16)
            if data != b"ping\n":
                raise ConnectionError("no echo")
            return time.monotonic() - start

    def test_cut_blocks_new_and_open_connections_and_clear_restores_them(self):
        self.assertLess(self.echo(), 0.1)
        open_conn = socket.create_connection((self.HOST, self.PORT), timeout=2)
        run("apply", "rabbitmq", "cut", "60", env=self.env)
        with self.assertRaises(socket.timeout):
            self.echo(timeout=2)
        open_conn.sendall(b"x\n")
        with self.assertRaises(socket.timeout):
            open_conn.recv(4)
        self.assertLess(self.echo(port=self.OTHER), 0.1, "the other link must stay healthy")
        run("clear", "rabbitmq", env=self.env)
        self.assertLess(self.echo(), 0.1)
        open_conn.close()

    def test_reject_refuses_connections_at_once(self):
        run("apply", "rabbitmq", "reject", "60", env=self.env)
        start = time.monotonic()
        with self.assertRaises(ConnectionRefusedError):
            self.echo()
        self.assertLess(time.monotonic() - start, 1.0)

    def test_delay_slows_down_only_its_link(self):
        self.need_netem()
        run("apply", "rabbitmq", "delay", "60", "delay=300ms", env=self.env)
        self.assertGreater(self.echo(), 0.29)
        self.assertLess(self.echo(port=self.OTHER), 0.1)

    def test_loss_and_rate_are_set_on_both_devices(self):
        self.need_netem()
        run("apply", "other", "loss", "60", "loss=3%", "rate=1mbit", env=self.env)
        out = subprocess.run(["tc", "qdisc", "show"], capture_output=True, text=True).stdout
        self.assertEqual(2, out.count("loss 3%"), out)
        self.assertEqual(2, out.count("rate 1Mbit"), out)

    def test_flap_takes_the_link_down_and_up(self):
        run("apply", "rabbitmq", "flap", "60", "down=2s", "up=2s", env=self.env)
        results = []
        for _ in range(8):
            try:
                self.echo(timeout=0.5)
                results.append(True)
            except OSError:
                results.append(False)
            time.sleep(0.5)
        self.assertIn(True, results)
        self.assertIn(False, results)

    def test_default_configuration_file_without_environment_variables(self):
        conf = "/etc/omb-netfault.conf"
        saved = open(conf).read() if os.path.exists(conf) else None
        with open(conf, "w") as f:
            f.write("OMB_NETFAULT_HOST=%s\nOMB_NETFAULT_LINKS=\"rabbitmq:%d other:%d\"\n" % (self.HOST, self.PORT, self.OTHER))
        try:
            env = {k: v for k, v in os.environ.items() if not k.startswith("OMB_NETFAULT_")}
            out = run("status", env=env).stdout
            self.assertIn("broker host %s" % self.HOST, out)
        finally:
            if saved is None:
                os.remove(conf)
            else:
                with open(conf, "w") as f:
                    f.write(saved)

    def test_fault_ends_by_itself_after_its_length_and_the_grace_time(self):
        run("apply", "rabbitmq", "cut", "1", env=self.env)
        with self.assertRaises(socket.timeout):
            self.echo(timeout=1)
        time.sleep(4)
        self.assertLess(self.echo(), 0.1)
        self.assertNotIn("rabbitmq:", run("status", env=self.env).stdout.split("Active faults", 1)[-1])


ECHO_SERVER = """
import socket, sys, threading
srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("0.0.0.0", int(sys.argv[1]))); srv.listen(50)
def serve(c):
    with c:
        while True:
            d = c.recv(4096)
            if not d:
                return
            c.sendall(d)
while True:
    c, _ = srv.accept()
    threading.Thread(target=serve, args=(c,), daemon=True).start()
"""

if __name__ == "__main__":
    unittest.main()
