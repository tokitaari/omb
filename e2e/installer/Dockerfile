# Test host for e2e/installer-e2e.sh: a new Rocky Linux or AlmaLinux server with systemd,
# firewalld, sudo and an SSH server. Podman and Ansible are missing, because the installer installs them.
# tar is missing too, as on a minimal installation.
#   docker build -t omb-e2e/installer-rocky9 e2e/installer
#   docker build -t omb-e2e/installer-alma9 --build-arg BASE=almalinux:9 e2e/installer
# For versions 8 and 10, use for example BASE=rockylinux/rockylinux:8 or BASE=almalinux:10.
# Behind a proxy that intercepts TLS, also give --network host --build-arg PROXY=<https proxy URL>.
# Put its CA certificate into e2e/installer/proxy-ca.crt (not committed).
ARG BASE=rockylinux/rockylinux:9
FROM ${BASE}
ARG PROXY=""
COPY proxy-ca.cr[t] /etc/pki/ca-trust/source/anchors/
RUN update-ca-trust \
 && sed -i -e 's/^mirrorlist=/#mirrorlist=/' \
      -e 's|^# *baseurl=https\?://dl.rockylinux.org|baseurl=https://dl.rockylinux.org|' \
      -e 's|^# *baseurl=https\?://repo.almalinux.org|baseurl=https://repo.almalinux.org|' /etc/yum.repos.d/*.repo \
 && if [ -n "$PROXY" ]; then echo "proxy=$PROXY" >> /etc/dnf/dnf.conf; fi \
 && dnf -y install systemd firewalld nftables sudo procps-ng openssh-server \
 && sed -i '/^proxy=/d' /etc/dnf/dnf.conf \
 && { ! rpm -q tar || rpm -e --nodeps tar; } \
 && systemctl enable firewalld sshd \
 && useradd -m -G wheel admin
STOPSIGNAL SIGRTMIN+3
CMD ["/sbin/init"]
