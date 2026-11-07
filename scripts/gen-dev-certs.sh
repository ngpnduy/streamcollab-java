#!/usr/bin/env sh
# Creates a development CA, a server certificate signed by it, and a client truststore.
#   STREAMCOLLAB_KEYSTORE_PASSWORD=<pw> ./scripts/gen-dev-certs.sh [extra-ip-or-dns ...]
# Example for a LAN demo: ./scripts/gen-dev-certs.sh 192.168.1.20
# Output (Git-ignored): config/certs/{dev-ca.p12,dev-ca.crt,server-keystore.p12,client-truststore.p12}
# Development use only. Clients must keep certificate and host-name verification enabled.
set -eu

: "${STREAMCOLLAB_KEYSTORE_PASSWORD:?Set STREAMCOLLAB_KEYSTORE_PASSWORD first}"
PW="$STREAMCOLLAB_KEYSTORE_PASSWORD"
TRUST_PW="${STREAMCOLLAB_TRUSTSTORE_PASSWORD:-changeit}"
DIR="config/certs"
KT="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"

SAN="dns:localhost,ip:127.0.0.1"
for extra in "$@"; do
  case "$extra" in
    *[!0-9.]*) SAN="$SAN,dns:$extra" ;;
    *) SAN="$SAN,ip:$extra" ;;
  esac
done

mkdir -p "$DIR"
rm -f "$DIR/dev-ca.p12" "$DIR/dev-ca.crt" "$DIR/server-keystore.p12" "$DIR/server.csr" "$DIR/server.crt" \
      "$DIR/client-truststore.p12"

"$KT" -genkeypair -alias devca -keyalg EC -groupname secp256r1 -dname "CN=StreamCollab Dev CA" \
      -ext bc:c -validity 365 -keystore "$DIR/dev-ca.p12" -storetype PKCS12 -storepass "$PW" -keypass "$PW"
"$KT" -exportcert -rfc -alias devca -keystore "$DIR/dev-ca.p12" -storepass "$PW" -file "$DIR/dev-ca.crt"

"$KT" -genkeypair -alias server -keyalg EC -groupname secp256r1 -dname "CN=localhost" -validity 365 \
      -keystore "$DIR/server-keystore.p12" -storetype PKCS12 -storepass "$PW" -keypass "$PW"
"$KT" -certreq -alias server -keystore "$DIR/server-keystore.p12" -storepass "$PW" -file "$DIR/server.csr"
"$KT" -gencert -rfc -alias devca -keystore "$DIR/dev-ca.p12" -storepass "$PW" -validity 365 \
      -infile "$DIR/server.csr" -outfile "$DIR/server.crt" \
      -ext "SAN=$SAN" -ext KU=digitalSignature -ext EKU=serverAuth
"$KT" -importcert -noprompt -alias devca -file "$DIR/dev-ca.crt" \
      -keystore "$DIR/server-keystore.p12" -storepass "$PW"
"$KT" -importcert -noprompt -alias server -file "$DIR/server.crt" \
      -keystore "$DIR/server-keystore.p12" -storepass "$PW"

"$KT" -importcert -noprompt -alias devca -file "$DIR/dev-ca.crt" \
      -keystore "$DIR/client-truststore.p12" -storetype PKCS12 -storepass "$TRUST_PW"

rm -f "$DIR/server.csr"
echo "Created $DIR/server-keystore.p12 (SAN: $SAN) and $DIR/client-truststore.p12"
