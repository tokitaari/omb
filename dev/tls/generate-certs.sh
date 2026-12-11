#!/usr/bin/env bash
# Generates a test certificate authority and certificates for the TLS brokers of the docker compose
# profile "tls" (docs/start-dev.md, section 9). Local development only: never use these files
# anywhere else. Runs with the bash 3.2 and the LibreSSL of macOS as well as with OpenSSL 3 on Linux.
#
#   dev/tls/generate-certs.sh           creates dev/tls/certs unless it exists
#   dev/tls/generate-certs.sh --force   replaces dev/tls/certs
#   OMB_DEV_TLS_DIR=/some/dir dev/tls/generate-certs.sh   writes elsewhere (used by the tests)
#
# Result (PEM files as in a Kubernetes Secret of type kubernetes.io/tls):
#   ca.crt, ca.key             the "OMB Dev CA"
#   rabbitmq/ tls.crt tls.key ca.crt   server certificate for localhost and rabbitmq-tls
#   ibmmq/    tls.crt tls.key ca.crt   server certificate for localhost and ibmmq-tls (CN=ibmmq-tls)
#   client/   tls.crt tls.key ca.crt   client certificate CN=omb-bridge (mutual TLS)
#   client.p12                 the client certificate and key as PKCS12, password omb-dev-store
set -eu

if [ -z "${BASH_VERSION:-}" ]; then
    exec bash "$0" "$@"
fi

DIR="${OMB_DEV_TLS_DIR:-$(cd "$(dirname "$0")" && pwd)/certs}"
STORE_PASSWORD="omb-dev-store"
DAYS=825

case "${1:-}" in
    --force) rm -rf "$DIR" ;;
    "") ;;
    *) echo "usage: $0 [--force]" >&2; exit 2 ;;
esac

if [ -f "$DIR/ca.crt" ]; then
    echo "Certificates exist in $DIR (use --force to replace them)."
    exit 0
fi

if ! command -v openssl >/dev/null 2>&1; then
    echo "openssl is missing; install it and run the script again." >&2
    exit 1
fi

mkdir -p "$DIR/rabbitmq" "$DIR/ibmmq" "$DIR/client"
CONFIG="$DIR/openssl.cnf"
cat > "$CONFIG" <<'CNF'
[req]
distinguished_name = dn
prompt = no
[dn]
CN = unused
[ca_ext]
basicConstraints = critical,CA:TRUE
keyUsage = critical,keyCertSign,cRLSign
subjectKeyIdentifier = hash
[rabbitmq_ext]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = serverAuth
subjectAltName = DNS:localhost,DNS:rabbitmq-tls,IP:127.0.0.1
[ibmmq_ext]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = serverAuth,clientAuth
subjectAltName = DNS:localhost,DNS:ibmmq-tls,IP:127.0.0.1
[client_ext]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = clientAuth
CNF

echo "Creating the OMB Dev CA"
openssl req -x509 -new -newkey rsa:2048 -nodes -keyout "$DIR/ca.key" -out "$DIR/ca.crt" -days "$DAYS" \
    -subj "/CN=OMB Dev CA" -config "$CONFIG" -extensions ca_ext 2>/dev/null

issue() {
    name="$1"
    subject="$2"
    echo "Creating $name/tls.crt ($subject)"
    openssl req -new -newkey rsa:2048 -nodes -keyout "$DIR/$name/tls.key" -out "$DIR/$name/tls.csr" \
        -subj "$subject" -config "$CONFIG" 2>/dev/null
    openssl x509 -req -in "$DIR/$name/tls.csr" -CA "$DIR/ca.crt" -CAkey "$DIR/ca.key" -CAcreateserial \
        -out "$DIR/$name/tls.crt" -days "$DAYS" -sha256 -extfile "$CONFIG" -extensions "${name}_ext" 2>/dev/null
    rm -f "$DIR/$name/tls.csr"
    cp "$DIR/ca.crt" "$DIR/$name/ca.crt"
}

issue rabbitmq "/CN=rabbitmq-tls"
issue ibmmq "/CN=ibmmq-tls"
issue client "/CN=omb-bridge"

echo "Creating client.p12 (password $STORE_PASSWORD)"
openssl pkcs12 -export -in "$DIR/client/tls.crt" -inkey "$DIR/client/tls.key" -certfile "$DIR/ca.crt" \
    -name omb-bridge -out "$DIR/client.p12" -passout "pass:$STORE_PASSWORD"

rm -f "$DIR/openssl.cnf" "$DIR/ca.srl"
# The broker containers run as other users and must read the server keys (development only).
chmod 755 "$DIR" "$DIR/rabbitmq" "$DIR/ibmmq" "$DIR/client"
chmod 644 "$DIR"/*/tls.key "$DIR"/*/tls.crt "$DIR"/*/ca.crt "$DIR/ca.crt" "$DIR/client.p12"
chmod 600 "$DIR/ca.key"

echo
echo "Done. Start the TLS brokers next:"
echo
echo "docker compose --profile tls up -d"
