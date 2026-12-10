#!/usr/bin/env python3
"""最小阿里云 ECS OpenAPI 客户端（RPC 签名，无第三方依赖）。"""
import base64
import hashlib
import hmac
import json
import os
import time
import urllib.parse
import urllib.request

CONF_PATH = os.path.expanduser("~/.aliyun_ecs.json")


def load_conf():
    with open(CONF_PATH) as f:
        return json.load(f)


def _percent_encode(value):
    return urllib.parse.quote(str(value), safe="~")


def call(action, params=None, region=None, conf=None):
    conf = conf or load_conf()
    region = region or conf["Region"]
    params = dict(params or {})
    params.update({
        "Action": action,
        "Format": "JSON",
        "Version": "2014-05-26",
        "AccessKeyId": conf["AccessKeyId"],
        "SignatureMethod": "HMAC-SHA1",
        "SignatureVersion": "1.0",
        "SignatureNonce": str(int(time.time() * 1000)) + os.urandom(4).hex(),
        "Timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "RegionId": region,
    })
    canonical = "&".join(
        f"{_percent_encode(k)}={_percent_encode(params[k])}" for k in sorted(params)
    )
    string_to_sign = "GET&%2F&" + _percent_encode(canonical)
    signature = base64.b64encode(
        hmac.new((conf["AccessKeySecret"] + "&").encode(), string_to_sign.encode(), hashlib.sha1).digest()
    ).decode()
    url = (
        f"https://ecs.{region}.aliyuncs.com/?Signature={_percent_encode(signature)}&{canonical}"
    )
    with urllib.request.urlopen(url, timeout=25) as resp:
        return json.loads(resp.read().decode())


if __name__ == "__main__":
    data = call("DescribeInstances", {"PageSize": 50})
    instances = data.get("Instances", {}).get("Instance", [])
    print(f"region={load_conf()['Region']} count={len(instances)}")
    for ins in instances:
        print("----")
        print("id      :", ins.get("InstanceId"))
        print("name    :", ins.get("InstanceName"))
        print("status  :", ins.get("Status"))
        print("type    :", ins.get("InstanceType"))
        print("public  :", ",".join(ins.get("PublicIpAddress", {}).get("IpAddress", []) or []))
        print("private :", ",".join(ins.get("VpcAttributes", {}).get("PrivateIpAddress", {}).get("IpAddress", []) or []))
        print("os      :", ins.get("OSName"))
        print("sg      :", ",".join(ins.get("SecurityGroupIds", {}).get("SecurityGroupId", []) or []))