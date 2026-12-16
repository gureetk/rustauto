#!/usr/bin/env bash
# Generate test-only X.509 v1 certificate fixtures for aap-core TLS tests.
#
# These keys are strictly for automated unit and integration tests and must
# never be used outside of tests.
#
# OpenSSL 3 defaults to X.509 v3 for `openssl req -x509`, so we convert the
# self-signed cert to a CSR and sign it with `openssl x509 -req` (without v3
# extensions), which produces a true X.509 v1 certificate.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${REPO_ROOT}/crates/aap-core/tests/fixtures"

mkdir -p "${OUT_DIR}"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

generate_v1_rsa() {
    local prefix="$1"
    local subj="$2"
    local serial="$3"

    openssl req -x509 -newkey rsa:2048 -nodes \
        -keyout "${OUT_DIR}/${prefix}_key.pem" \
        -out "${TMP_DIR}/${prefix}_tmp.pem" \
        -days 36500 \
        -subj "${subj}"

    openssl x509 -x509toreq \
        -in "${TMP_DIR}/${prefix}_tmp.pem" \
        -signkey "${OUT_DIR}/${prefix}_key.pem" \
        -out "${TMP_DIR}/${prefix}_req.pem"

    openssl x509 -req \
        -in "${TMP_DIR}/${prefix}_req.pem" \
        -signkey "${OUT_DIR}/${prefix}_key.pem" \
        -out "${OUT_DIR}/${prefix}_cert.pem" \
        -days 36500 \
        -set_serial "${serial}"
}

generate_v1_ecdsa() {
    local prefix="$1"
    local subj="$2"
    local serial="$3"

    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
        -keyout "${OUT_DIR}/${prefix}_key.pem" \
        -out "${TMP_DIR}/${prefix}_tmp.pem" \
        -days 36500 \
        -subj "${subj}"

    openssl x509 -x509toreq \
        -in "${TMP_DIR}/${prefix}_tmp.pem" \
        -signkey "${OUT_DIR}/${prefix}_key.pem" \
        -out "${TMP_DIR}/${prefix}_req.pem"

    openssl x509 -req \
        -in "${TMP_DIR}/${prefix}_req.pem" \
        -signkey "${OUT_DIR}/${prefix}_key.pem" \
        -out "${OUT_DIR}/${prefix}_cert.pem" \
        -days 36500 \
        -set_serial "${serial}"
}

# 1. X.509 v1 RSA-2048 certificate and matching private key.
generate_v1_rsa "rsa_v1" "/CN=rustauto-test-rsa" 1

# 2. X.509 v1 ECDSA P-256 certificate and matching private key.
generate_v1_ecdsa "ecdsa_v1" "/CN=rustauto-test-ecdsa" 2

# 3. Deliberately mismatched pair: an X.509 v1 RSA-2048 cert paired with an
#    unrelated RSA-2048 private key.
openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "${TMP_DIR}/mismatch_signing_key.pem" \
    -out "${TMP_DIR}/mismatch_tmp.pem" \
    -days 36500 \
    -subj "/CN=rustauto-test-mismatched"

openssl x509 -x509toreq \
    -in "${TMP_DIR}/mismatch_tmp.pem" \
    -signkey "${TMP_DIR}/mismatch_signing_key.pem" \
    -out "${TMP_DIR}/mismatch_req.pem"

openssl x509 -req \
    -in "${TMP_DIR}/mismatch_req.pem" \
    -signkey "${TMP_DIR}/mismatch_signing_key.pem" \
    -out "${OUT_DIR}/mismatched_cert.pem" \
    -days 36500 \
    -set_serial 3

openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 \
    -out "${OUT_DIR}/mismatched_key.pem"

# 4. Expired X.509 v1 ECDSA P-256 certificate and matching private key, to
#    verify that expired certificates are accepted (logging a warning only).
mkdir -p "${TMP_DIR}/ca"
: > "${TMP_DIR}/ca/index.txt"
echo "04" > "${TMP_DIR}/ca/serial"
cat > "${TMP_DIR}/ca/ca.cnf" <<EOF
[ca]
default_ca = test_ca
[test_ca]
dir = ${TMP_DIR}/ca
database = \$dir/index.txt
new_certs_dir = \$dir
serial = \$dir/serial
default_md = sha256
policy = policy_any
[policy_any]
commonName = supplied
EOF

openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
    -keyout "${OUT_DIR}/expired_v1_key.pem" \
    -out "${TMP_DIR}/expired_req.pem" \
    -subj "/CN=rustauto-test-expired"

openssl ca -batch -selfsign \
    -config "${TMP_DIR}/ca/ca.cnf" \
    -keyfile "${OUT_DIR}/expired_v1_key.pem" \
    -in "${TMP_DIR}/expired_req.pem" \
    -out "${OUT_DIR}/expired_v1_cert.pem" \
    -startdate 20200101000000Z \
    -enddate 20210101000000Z \
    -notext

echo "Generated test fixtures in ${OUT_DIR}:"
for cert in rsa_v1_cert.pem ecdsa_v1_cert.pem mismatched_cert.pem expired_v1_cert.pem; do
    echo "=== ${cert} ==="
    openssl x509 -in "${OUT_DIR}/${cert}" -noout -text | grep -E "Version:|Subject:|Public Key Algorithm:|Not Before|Not After"
done
