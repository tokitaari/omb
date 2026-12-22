#!/bin/sh
# Starts systemd in a test host with cgroups v2 on a test machine that has cgroups v1. Podman 6
# (version 10 of RHEL and its rebuilds) does not run with cgroups v1. The container gets its own part
# of the cgroups v2 tree of the kernel. That tree has no controllers, thus Podman cannot limit the
# number of processes.
set -e
mkdir -p /etc/containers/containers.conf.d
printf '[containers]\npids_limit = 0\n' > /etc/containers/containers.conf.d/50-e2e.conf
mkdir -p /run/cgroup2
mount -t cgroup2 none /run/cgroup2
mkdir -p "/run/cgroup2/omb-e2e-$1"
echo $$ > "/run/cgroup2/omb-e2e-$1/cgroup.procs"
umount /run/cgroup2
exec unshare --cgroup --mount --propagation private sh -c \
  'umount -R /sys/fs/cgroup && mount -t cgroup2 cgroup2 /sys/fs/cgroup && exec /sbin/init'
