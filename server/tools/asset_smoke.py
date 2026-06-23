#!/usr/bin/env python3
import argparse
import hashlib
import json
import os
from urllib.request import Request, urlopen


def request_json(request):
    with urlopen(request, timeout=10) as response:
        return json.loads(response.read().decode())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:8787")
    parser.add_argument("--token", default=os.environ.get("SYNCINPUT_TOKEN"))
    args = parser.parse_args()

    blob = b"syncinput-asset"
    digest = hashlib.sha256(blob).hexdigest()
    init_body = json.dumps({
        "room_id": "asset_smoke",
        "device_id": "asset_smoke_client",
        "token": args.token,
        "name": "asset.bin",
        "mime": "application/octet-stream",
        "size": len(blob),
        "sha256": digest,
    }).encode()
    init_req = Request(
        args.base_url.rstrip("/") + "/v1/assets/init",
        data=init_body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    init = request_json(init_req)
    asset_id = init["asset_id"]

    upload_req = Request(
        args.base_url.rstrip("/") + f"/v1/assets/{asset_id}",
        data=blob,
        headers={"Authorization": f"Bearer {args.token or ''}"},
        method="PUT",
    )
    request_json(upload_req)

    with urlopen(args.base_url.rstrip("/") + f"/v1/assets/{asset_id}", timeout=10) as response:
        downloaded = response.read()

    downloaded_digest = hashlib.sha256(downloaded).hexdigest()
    assert downloaded_digest == digest, (downloaded_digest, digest)
    print(f"OK asset_id={asset_id} sha256={downloaded_digest}")


if __name__ == "__main__":
    main()
