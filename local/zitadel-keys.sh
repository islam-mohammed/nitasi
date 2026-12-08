#!/bin/sh
# Makes the local-only keys of Zitadel's two System API users, once, into local/generated/zitadel,
# which git ignores (compose.yaml, docs/sign-in.md, "Zitadel itself"):
#
# - nitasi-setup: the command that creates tenants makes and removes their instances with it;
# - login-client: the sign-in pages serve every instance with it.
#
# Each private key stays on this machine and is never committed; Zitadel is given the public key.
# Production keeps its own keys in the secrets store (P1-29, P1-30). Run by the zitadel-keys
# service, with this repository's local/ folder at /local.
set -eu
keys=/local/generated/zitadel
mkdir -p "$keys" /local/generated/sign-in-keys
for user in nitasi-setup login-client; do
	if [ ! -s "$keys/$user.pem" ] || [ ! -s "$keys/$user.pub.pem" ]; then
		openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$keys/$user.pem.tmp"
		openssl pkey -in "$keys/$user.pem.tmp" -pubout -out "$keys/$user.pub.pem"
		mv "$keys/$user.pem.tmp" "$keys/$user.pem"
		echo "Made the local key of $user"
	fi
done
# Readable by the sign-in pages' container and by the command on this machine, which run as other
# users. These keys open nothing but this machine's own Zitadel.
chmod 644 "$keys"/*.pem
# The local-only key with which the core seals sessions (docs/sign-in.md, step 5), read by the
# `local` profile. Made once; a new one signs everybody out of this machine's core.
secrets=/local/generated/core-secrets
mkdir -p "$secrets"
if [ ! -s "$secrets/NITASI_SESSION_KEY" ]; then
	openssl rand -base64 32 > "$secrets/NITASI_SESSION_KEY.tmp"
	mv "$secrets/NITASI_SESSION_KEY.tmp" "$secrets/NITASI_SESSION_KEY"
	echo "Made the local session key of the core"
fi
chmod 600 "$secrets/NITASI_SESSION_KEY"
# The folders belong to whoever owns this repository on the machine, so that the command that
# creates tenants can put their keys beside these.
chown -R "$(stat -c '%u:%g' /local/zitadel-keys.sh)" /local/generated
