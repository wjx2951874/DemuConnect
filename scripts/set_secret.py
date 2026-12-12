#!/usr/bin/env python3
"""把 R2 token 写进仓库 secret，之后 CI 构建完能自动发布到 dl.handemu.com。

用法: GH_TOKEN=xxx R2_TOKEN=xxx python3 set_secret.py
"""
import base64
import json
import os
import urllib.request

from nacl import public

PAT = os.environ["GH_TOKEN"]
R2 = os.environ["R2_TOKEN"]
REPO = "wjx2951874/DemuConnect"
HDR = {"Authorization": "token " + PAT, "Accept": "application/vnd.github+json"}


class NoProxy(urllib.request.ProxyHandler):
    def __init__(self):
        super().__init__({})


OPENER = urllib.request.build_opener(NoProxy)


def api(path, method="GET", body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(
        "https://api.github.com" + path,
        data=data,
        headers={**HDR, "Content-Type": "application/json"},
        method=method,
    )
    return json.loads(OPENER.open(req, timeout=30).read() or b"{}")


key = api("/repos/%s/actions/secrets/public-key" % REPO)
sealed = public.SealedBox(public.PublicKey(base64.b64decode(key["key"])))
encrypted = base64.b64encode(sealed.encrypt(R2.encode())).decode()
api(
    "/repos/%s/actions/secrets/CLOUDFLARE_API_TOKEN" % REPO,
    method="PUT",
    body={"encrypted_value": encrypted, "key_id": key["key_id"]},
)
print("secret updated")
print([s["name"] for s in api("/repos/%s/actions/secrets" % REPO)["secrets"]])
