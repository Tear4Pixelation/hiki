#!/usr/bin/env python3
"""Tells what an App Store Connect API key can do, without a browser login.

Usage: check-app-store-key.py AuthKey_XXXXXXXXXX.p8 [ISSUER_ID] [KEY_ID]

Only sends GET requests to api.appstoreconnect.apple.com. The private key never leaves this computer: openssl signs a
token with it that is valid for five minutes. KEY_ID is taken from the file name if it is left out.
"""
import base64
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

API = "https://api.appstoreconnect.apple.com/v1/"


def base64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def raw_signature(der):
    """The two 32-byte numbers of an ECDSA P-256 signature, out of openssl's DER form (as JWT wants them)."""
    numbers = []
    position = 2
    for i in range(2):
        length = der[position + 1]
        number = der[position + 2:position + 2 + length]
        numbers.append(int.from_bytes(number, "big").to_bytes(32, "big"))
        position += 2 + length
    return b"".join(numbers)


def make_token(key_path, key_id, issuer_id):
    now = int(time.time())
    header = {"alg": "ES256", "kid": key_id, "typ": "JWT"}
    claims = {"iat": now, "exp": now + 300, "aud": "appstoreconnect-v1"}
    claims.update({"iss": issuer_id} if issuer_id else {"sub": "user"})
    unsigned = ".".join(base64url(json.dumps(part).encode()) for part in (header, claims))
    signed = subprocess.run(["openssl", "dgst", "-sha256", "-sign", key_path], input=unsigned.encode(), capture_output=True)
    if signed.returncode != 0:
        sys.exit("openssl can't read this key file: " + signed.stderr.decode().strip())
    return unsigned + "." + base64url(raw_signature(signed.stdout))


def get(token, path):
    request = urllib.request.Request(API + path, headers={"Authorization": "Bearer " + token})
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return response.status, json.load(response).get("data", [])
    except urllib.error.HTTPError as error:
        return error.code, []
    except (urllib.error.URLError, TimeoutError) as error:
        sys.exit(f"Could not reach Apple: {error}")


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    key_path = sys.argv[1]
    issuer_id = sys.argv[2] if len(sys.argv) > 2 else None
    name_match = re.search(r"_([A-Z0-9]{10})\b", key_path.rsplit("/", 1)[-1])
    key_id = sys.argv[3] if len(sys.argv) > 3 else name_match and name_match.group(1)
    if not key_id:
        sys.exit("The file name holds no Key ID; pass it as the third argument.")

    token = make_token(key_path, key_id, issuer_id)
    paths = {"apps": "apps?limit=50", "bundle IDs": "bundleIds?limit=50", "certificates": "certificates?limit=50", "users": "users?limit=1"}
    with ThreadPoolExecutor() as pool:
        answers = dict(zip(paths, pool.map(lambda path: get(token, path), paths.values())))

    print(f"Key ID {key_id}, tested as {'a team key' if issuer_id else 'an individual key (no Issuer ID given)'}")
    for name, (status, _) in answers.items():
        meaning = {200: "allowed", 401: "key not accepted", 403: "refused"}.get(status, "unexpected answer")
        print(f"  {name}: {meaning} (HTTP {status})")
    for app in answers["apps"][1]:
        print(f"  app: {app['attributes']['name']} ({app['attributes']['bundleId']})")
    for bundle in answers["bundle IDs"][1]:
        print(f"  bundle ID: {bundle['attributes']['identifier']}, team prefix {bundle['attributes'].get('seedId')}")
    for certificate in answers["certificates"][1]:
        details = certificate["attributes"]
        print(f"  certificate: {details['certificateType']}, expires {(details.get('expirationDate') or '?')[:10]}")

    statuses = {name: status for name, (status, _) in answers.items()}
    print()
    if all(status == 401 for status in statuses.values()):
        print("Apple did not accept it. " + (
            "A wrong Issuer ID or Key ID, a revoked key, or a key of another kind (such as push notifications)."
            if issuer_id else "Without an Issuer ID only individual keys can work: get the Issuer ID and run this again."))
    elif not issuer_id:
        print("An individual key. It can't manage signing: ask for a team key.")
    elif statuses["users"] == 200 and statuses["certificates"] == 200:
        print("A working team key that can read users and certificates: very likely Admin.")
    else:
        print("A working team key, but probably not Admin: it may upload builds, but not manage signing by itself.")


if __name__ == "__main__":
    main()
