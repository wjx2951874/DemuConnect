#!/usr/bin/env python3
"""等 GitHub Actions 构建完成并下载 DemuConnect APK。

用法: GH_TOKEN=xxx python3 fetch_apk.py <sha> <输出目录> <版本号>
脚本不保存任何凭据，token 只从环境变量读。
"""
import io, json, os, sys, time, urllib.error, urllib.request, zipfile

PAT = os.environ.get("GH_TOKEN", "").strip()
REPO = os.environ.get("GH_REPO", "wjx2951874/DemuConnect")
HDR = {"Authorization": "token " + PAT, "Accept": "application/vnd.github+json"}


class NoRedir(urllib.request.HTTPRedirectHandler):
    """默认 opener 会自动跟随 302 把 42MB 拉进内存，这里必须拦下来自己取 Location。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# 这台机器上 api.github.com 被解析到内网代理，走代理会返回 503/403，
# 必须显式清空 ProxyHandler 直连（等价 curl --noproxy '*'）。
NO_PROXY = urllib.request.ProxyHandler({})
OPENER = urllib.request.build_opener(NO_PROXY, NoRedir())
PLAIN = urllib.request.build_opener(NO_PROXY)


def api(path):
    req = urllib.request.Request("https://api.github.com" + path, headers=HDR)
    return json.loads(PLAIN.open(req, timeout=30).read())


def main():
    if not PAT:
        print("缺少 GH_TOKEN 环境变量")
        return 1
    sha, out, ver = sys.argv[1], sys.argv[2], sys.argv[3]
    run = None
    for _ in range(80):
        runs = api("/repos/%s/actions/runs?per_page=20" % REPO)["workflow_runs"]
        cand = [r for r in runs if r["head_sha"] == sha]
        if cand:
            run = cand[0]
            if run["status"] == "completed":
                break
        time.sleep(15)
    if not run or run["status"] != "completed":
        print("TIMEOUT")
        return 2
    print("run", run["id"], run["conclusion"])
    if run["conclusion"] != "success":
        return 3
    arts = api("/repos/%s/actions/runs/%d/artifacts" % (REPO, run["id"]))["artifacts"]
    art = next(a for a in arts if a["name"] == "DemuConnect-apk")
    url = art["archive_download_url"]
    os.makedirs(out, exist_ok=True)
    data = None
    for _ in range(5):
        try:
            OPENER.open(urllib.request.Request(url, headers=HDR), timeout=30)
        except urllib.error.HTTPError as e:
            if e.code == 302:
                data = PLAIN.open(e.headers["Location"], timeout=600).read()
                break
            print("artifact http", e.code)
        except Exception as e:  # noqa: BLE001
            print("err", e)
        time.sleep(10)
    if not data:
        return 5
    z = zipfile.ZipFile(io.BytesIO(data))
    src = next(n for n in z.namelist() if n.endswith(".apk"))
    dst = os.path.join(out, "DemuConnect-%s.apk" % ver)
    with open(dst, "wb") as f:
        f.write(z.read(src))
    print("saved", dst, os.path.getsize(dst))
    return 0


if __name__ == "__main__":
    sys.exit(main())
