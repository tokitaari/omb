# Test host for e2e/rhel-quadlet-e2e.sh: systemd as PID 1 with Podman 5.4 (Quadlet), the Podman
# version RHEL 9.6 ships. Ubuntu-based, because RHEL packages need a subscription; Quadlet, Podman
# secrets and health checks behave the same. Ubuntu 25.10 (systemd 257) rather than 26.04: systemd 259
# refuses to boot where the container runtime caps RLIMIT_CORE at 0, as some sandboxed hosts do.
#   docker build -t omb-e2e/systemd-podman e2e/rhel
# Behind a TLS-intercepting proxy, also pass --network host --build-arg PROXY=<https proxy URL> and
# put its CA certificate into e2e/rhel/proxy-ca.crt (not committed).
ARG BASE=ubuntu:25.10
FROM ${BASE}
ARG PROXY=""
COPY proxy-ca.cr[t] /usr/local/share/ca-certificates/
RUN if [ -n "$PROXY" ]; then \
      sed -i 's#http://#https://#g' /etc/apt/sources.list.d/ubuntu.sources; \
      printf 'Acquire::https::Proxy "%s";\nAcquire::https::CaInfo "/usr/local/share/ca-certificates/proxy-ca.crt";\n' "$PROXY" > /etc/apt/apt.conf.d/90proxy; \
    fi \
 && apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      systemd systemd-sysv podman netavark aardvark-dns fuse-overlayfs uidmap nftables iptables python3 sudo ca-certificates curl \
 && rm -rf /var/lib/apt/lists/* /etc/apt/apt.conf.d/90proxy
STOPSIGNAL SIGRTMIN+3
CMD ["/sbin/init"]
