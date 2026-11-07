#!/usr/bin/env sh
# TLS handshake + login check against a running server (no Client Agent needed).
#   ./scripts/probe-login.sh alice [--logout]       password: prompt or STREAMCOLLAB_PROBE_PASSWORD
set -eu
USER_ID="${1:?user id required}"
shift
exec java -cp target/classes org.streamcollab.server.app.ControlProbe --host "${STREAMCOLLAB_HOST:-localhost}" \
     --port "${STREAMCOLLAB_PORT:-9000}" --truststore config/certs/client-truststore.p12 --user "$USER_ID" "$@"
