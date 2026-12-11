# PostgreSQL image for the built-in database test (e2e/kind-e2e-postgresql.sh) where the
# CloudNativePG images on ghcr.io cannot be pulled. Same as the official image, except that the
# postgres user has UID and GID 26, which CloudNativePG expects.
#   docker build -t omb-e2e/postgresql:18.7 e2e/postgresql
#   PG_IMAGE=omb-e2e/postgresql:18.7 e2e/kind-e2e-postgresql.sh
FROM postgres:18.7
RUN groupdel tape && groupmod -g 26 postgres && usermod -u 26 -g 26 postgres \
 && chown -R postgres:postgres /var/run/postgresql /var/lib/postgresql
