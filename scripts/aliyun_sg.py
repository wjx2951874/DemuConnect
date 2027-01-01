import json, os, sys
from alibabacloud_ecs20140526.client import Client
from alibabacloud_ecs20140526 import models
from alibabacloud_tea_openapi import models as oa

AK = os.environ["ALIYUN_AK"]
SK = os.environ["ALIYUN_SK"]
REGION = "cn-hongkong"
INSTANCE = "i-j6c2ypwk2l51ztag9tjz"

cfg = oa.Config(access_key_id=AK, access_key_secret=SK, region_id=REGION)
cfg.endpoint = "ecs.%s.aliyuncs.com" % REGION
cli = Client(cfg)

# 实例 -> 安全组
req = models.DescribeInstancesRequest(region_id=REGION, instance_ids=[INSTANCE])
resp = cli.describe_instances(req)
insts = resp.body.instances.instance
if not insts:
    print("no instance"); sys.exit()
sg = insts[0].security_group_ids.security_group_id
print("security groups:", sg)

for gid in sg:
    attr = cli.describe_security_group_attribute(
        models.DescribeSecurityGroupAttributeRequest(region_id=REGION, security_group_id=gid, direction="ingress"))
    rules = attr.body.permissions.permission
    print("\n== %s ingress ==" % gid)
    for r in rules:
        print("proto=%s port=%s cidr=%s policy=%s desc=%s" % (
            r.ip_protocol, r.port_range, r.source_cidr_ip, r.policy, r.description or ""))
