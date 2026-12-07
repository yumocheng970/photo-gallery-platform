#!/usr/bin/env python3
"""Fake `aws`, `eksctl` and `kubectl` for scripts/aws/test-teardown.sh. NEVER contacts AWS.

Installed as three symlinks (aws, eksctl, kubectl) in a temp bin directory placed first on PATH. Behaviour is driven
by a JSON "cloud state" file ($FAKE_STATE); every call is appended to $FAKE_LOG. Only the calls that
90-teardown.sh / 99-verify-teardown.sh / lib.sh residual_check make are implemented; anything else fails loudly so
an unexpected call is caught by the test instead of silently passing.
"""
import json
import os
import sys

STATE_PATH = os.environ["FAKE_STATE"]
LOG_PATH = os.environ["FAKE_LOG"]
TOOL = os.path.basename(sys.argv[0])
ARGS = sys.argv[1:]

with open(STATE_PATH) as f:
    S = json.load(f)


def save():
    with open(STATE_PATH, "w") as f:
        json.dump(S, f, indent=1)


def log(kind="call"):
    with open(LOG_PATH, "a") as f:
        f.write(json.dumps({"tool": TOOL, "args": ARGS, "kind": kind}) + "\n")


def out(*lines):
    for line in lines:
        print(line)
    sys.exit(0)


def err(code, msg, rc=254):
    sys.stderr.write(f"An error occurred ({code}) when calling the operation: {msg}\n")
    sys.exit(rc)


def flag(name, default=None):
    if name in ARGS:
        i = ARGS.index(name)
        return ARGS[i + 1] if i + 1 < len(ARGS) else default
    return default


def flags(name):
    """All values after one occurrence of a multi-value flag (until the next --flag)."""
    if name not in ARGS:
        return []
    i = ARGS.index(name) + 1
    vals = []
    while i < len(ARGS) and not ARGS[i].startswith("--"):
        vals.append(ARGS[i])
        i += 1
    return vals


def text(items):
    """aws --output text of a list: tab-separated, empty list prints nothing."""
    out("\t".join(items)) if items else out()


log()
deny = S.get("deny", [])        # list of "service op" strings that return AccessDenied
if TOOL == "aws" and len(ARGS) >= 2 and f"{ARGS[0]} {ARGS[1]}" in deny:
    err("AccessDenied", f"User is not authorized to perform {ARGS[0]}:{ARGS[1]}")

# ------------------------------------------------------------------------------------------------- aws
def aws():
    svc, op = ARGS[0], ARGS[1]
    q = flag("--query", "")
    key = f"{svc} {op}"
    acct, region = S["account"], "us-east-1"

    if key == "sts get-caller-identity":
        out(acct)

    # ---- S3
    if key == "s3api list-buckets":
        text([b for b in S["buckets"] if f"'{b}'" in q])
    if key == "s3api put-bucket-notification-configuration":
        b = flag("--bucket")
        if b not in S["buckets"]:
            err("NoSuchBucket", "The specified bucket does not exist")
        log("mutate"); out()
    if svc == "s3" and op == "rm":
        b = ARGS[2].replace("s3://", "")
        if b not in S["buckets"]:
            err("NoSuchBucket", "The specified bucket does not exist")
        log("mutate"); out()
    if key == "s3api delete-bucket":
        b = flag("--bucket")
        if b not in S["buckets"]:
            err("NoSuchBucket", "The specified bucket does not exist")
        del S["buckets"][b]; save(); log("delete"); out()

    # ---- Lambda / Logs / SQS
    if key == "lambda get-function":
        fn = S["functions"].get(flag("--function-name"))
        if fn is None:
            err("ResourceNotFoundException", "Function not found")
        out(fn["tags"].get("project", "None"))
    if key == "lambda list-functions":
        text([n for n in S["functions"] if f"'{n}'" in q])
    if key == "lambda delete-function":
        n = flag("--function-name")
        if n not in S["functions"]:
            err("ResourceNotFoundException", "Function not found")
        del S["functions"][n]; save(); log("delete"); out()
    if key == "logs list-tags-log-group":
        g = S["log_groups"].get(flag("--log-group-name"))
        if g is None:
            err("ResourceNotFoundException", "The specified log group does not exist.")
        out(g["tags"].get("project", "None"))
    if key == "logs delete-log-group":
        g = flag("--log-group-name")
        if g not in S["log_groups"]:
            err("ResourceNotFoundException", "The specified log group does not exist.")
        del S["log_groups"][g]; save(); log("delete"); out()
    if key == "logs describe-log-groups":
        p = flag("--log-group-name-prefix")
        text([g for g in S["log_groups"] if g.startswith(p)])
    if key == "sqs get-queue-url":
        n = flag("--queue-name")
        if n not in S["queues"]:
            err("AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist.")
        out(f"https://sqs.{region}.amazonaws.com/{acct}/{n}")
    if key == "sqs list-queue-tags":
        n = flag("--queue-url").rsplit("/", 1)[1]
        out(S["queues"][n]["tags"].get("project", "None"))
    if key == "sqs delete-queue":
        n = flag("--queue-url").rsplit("/", 1)[1]
        S["queues"].pop(n, None); save(); log("delete"); out()
    if key == "sqs list-queues":
        p = flag("--queue-name-prefix")
        text([f"https://sqs.{region}.amazonaws.com/{acct}/{n}" for n in S["queues"] if n.startswith(p)])

    # ---- EKS
    c = S.get("cluster")
    if key == "eks describe-cluster":
        if c is None:
            err("ResourceNotFoundException", "No cluster found for name: photo-gallery.")
        if "clusterSecurityGroupId" in q:
            out(c["sg"])
        out(c["status"])
    if key == "eks list-clusters":
        text(["photo-gallery"] if c else [])
    if key == "eks update-kubeconfig":
        S["contexts"].append(flag("--alias")); save(); log("mutate-local"); out()

    # ---- EC2
    if key == "ec2 describe-vpcs":
        vpcs = [v for v, d in S["vpcs"].items() if d.get("cluster") == "photo-gallery"]
        out(vpcs[0] if vpcs else "None")
    if key == "ec2 describe-security-groups":
        f = " ".join(flags("--filters"))
        ids = [g for g, d in S["sgs"].items()
               if f"Values={d['name']}" in f
               and ("vpc-id" not in f or f"Values={d['vpc']}" in f)
               and ("tag:project" not in f or d["tags"].get("project") == "photo-gallery")]
        if "SecurityGroups[0]" in q:
            out(ids[0] if ids else "None")
        text(ids)
    if key == "ec2 revoke-security-group-ingress":
        log("mutate"); out()
    if key == "ec2 describe-network-interfaces":
        g = flag("--filters").split("Values=")[1]
        sg = S["sgs"].get(g, {"enis": 0})
        if sg["enis"] > 0:
            ids = [f"eni-{i}" for i in range(sg["enis"])]
            if S.get("enis_released_per_poll", 1):
                sg["enis"] -= 1
                save()
            text(ids)
        text([])
    if key == "ec2 delete-security-group":
        g = flag("--group-id")
        if g not in S["sgs"]:
            err("InvalidGroup.NotFound", f"The security group '{g}' does not exist")
        if S["sgs"][g]["enis"] > 0:
            err("DependencyViolation", "resource has a dependent object", 254)
        del S["sgs"][g]; save(); log("delete"); out()
    if key == "ec2 describe-vpc-endpoints":
        f = " ".join(flags("--filters"))
        text([e for e, d in S["endpoints"].items()
              if d["tags"].get("project") == "photo-gallery" and ("vpc-id" not in f or f"Values={d['vpc']}" in f)])
    if key == "ec2 delete-vpc-endpoints":
        for e in flags("--vpc-endpoint-ids"):
            S["endpoints"].pop(e, None)
        save(); log("delete"); out()
    if key == "ec2 describe-instances":
        text(S.get("instances", []))
    if key == "ec2 describe-volumes":
        text([])
    if key == "resourcegroupstaggingapi get-resources":
        types = " ".join(flags("--resource-type-filters"))
        text(S.get("tagged_lbs", []) if "elasticloadbalancing" in types else [])

    # ---- CloudFormation
    st = S["stacks"]
    if key == "cloudformation list-stacks":
        rows = [f"{n}\t{d['status']}" for n, d in st.items() if d["status"] != "DELETE_COMPLETE"]
        out(*rows) if rows else out()
    if key == "cloudformation describe-stacks":
        n = flag("--stack-name")
        if n not in st or st[n]["status"] == "DELETE_COMPLETE":
            err("ValidationError", f"Stack with id {n} does not exist")
        if "Tags" in q:
            out(st[n]["tags"].get("alpha.eksctl.io/cluster-name", "None"))
        out(st[n]["status"])
    if key == "cloudformation delete-stack":
        n = flag("--stack-name")
        S.setdefault("stack_delete_order", []).append(n)
        d = st.get(n)
        if d is None or d["status"] == "DELETE_COMPLETE":
            out()
        log("delete")
        blocked = d.get("fail_delete", 0) > 0 or (
            n.endswith("-cluster") and any(g["vpc"] in d.get("owns_vpcs", []) for g in S["sgs"].values()))
        if blocked:
            d["fail_delete"] = max(0, d.get("fail_delete", 0) - 1)
            d["status"] = "DELETE_FAILED"
        else:
            d["status"] = "DELETE_COMPLETE"
            for v in d.get("owns_vpcs", []):
                S["vpcs"].pop(v, None)
            if d.get("owns_cluster"):
                S["cluster"] = None
            if d.get("owns_instances"):
                S["instances"] = []
        save(); out()
    if key == "cloudformation wait":
        n = flag("--stack-name")
        if st.get(n, {"status": "DELETE_COMPLETE"})["status"] == "DELETE_COMPLETE":
            out()
        sys.stderr.write("Waiter StackDeleteComplete failed: Waiter encountered a terminal failure state\n")
        sys.exit(255)
    if key == "cloudformation list-stack-resources":
        out(*["\t".join(r) for r in st[flag("--stack-name")].get("blocked", [])])
    if key == "cloudformation describe-stack-events":
        out(*[f"{r[0]}\t{r[3]}" for r in st[flag("--stack-name")].get("blocked", [])])

    # ---- IAM / ECR
    if key == "iam list-open-id-connect-providers":
        text(list(S["oidc"]))
    if key == "iam list-open-id-connect-provider-tags":
        out(S["oidc"][flag("--open-id-connect-provider-arn")].get("cluster", "None"))
    if key == "iam delete-open-id-connect-provider":
        S["oidc"].pop(flag("--open-id-connect-provider-arn"), None); save(); log("delete"); out()
    if key == "ecr list-tags-for-resource":
        repo = flag("--resource-arn").split(":repository/")[1]
        if repo not in S["repos"]:
            err("RepositoryNotFoundException", f"The repository with name '{repo}' does not exist")
        out(S["repos"][repo]["tags"].get("project", "None"))
    if key == "ecr delete-repository":
        r = flag("--repository-name")
        if r not in S["repos"]:
            err("RepositoryNotFoundException", "does not exist")
        del S["repos"][r]; save(); log("delete"); out()
    if key == "ecr describe-repositories":
        text([r for r in S["repos"] if r.startswith("photo-gallery/")])
    roles = S["roles"]
    if key == "iam list-role-tags":
        r = roles.get(flag("--role-name"))
        if r is None:
            err("NoSuchEntity", "The role cannot be found")
        out(r["tags"].get("project", "None"))
    if key == "iam list-attached-role-policies":
        text(roles[flag("--role-name")]["attached"])
    if key == "iam list-role-policies":
        text(roles[flag("--role-name")]["inline"])
    if key == "iam detach-role-policy":
        roles[flag("--role-name")]["attached"].remove(flag("--policy-arn")); save(); log("mutate"); out()
    if key == "iam delete-role-policy":
        roles[flag("--role-name")]["inline"].remove(flag("--policy-name")); save(); log("mutate"); out()
    if key == "iam delete-role":
        r = flag("--role-name")
        if roles[r]["attached"] or roles[r]["inline"]:
            err("DeleteConflict", "Cannot delete entity, must detach all policies first.")
        del roles[r]; save(); log("delete"); out()
    if key == "iam list-roles":
        text([r for r in roles if r.startswith("photo-gallery-")])

    sys.stderr.write(f"fake aws: unexpected call {ARGS}\n")
    sys.exit(99)


# ------------------------------------------------------------------------------------------------- eksctl
def eksctl():
    if ARGS[:2] != ["delete", "cluster"]:
        sys.stderr.write(f"fake eksctl: unexpected call {ARGS}\n"); sys.exit(99)
    if S.get("eksctl_delete_fails"):
        sys.stderr.write("Error: simulated eksctl failure (e.g. cluster not found, stacks remain)\n"); sys.exit(1)
    log("delete")
    # Like eksctl: delete the dependent stacks, then the cluster stack; stop at the first failure.
    names = sorted(S["stacks"], key=lambda n: n.endswith("-cluster"))
    for n in names:
        d = S["stacks"][n]
        if d["status"] == "DELETE_COMPLETE":
            continue
        if d.get("fail_delete", 0) > 0:
            d["status"] = "DELETE_FAILED"; save()
            sys.stderr.write(f"Error: stack {n} DELETE_FAILED\n"); sys.exit(1)
        d["status"] = "DELETE_COMPLETE"
    S["cluster"] = None; S["vpcs"] = {}; S["instances"] = []; S["oidc"] = {}
    save(); sys.exit(0)


# ------------------------------------------------------------------------------------------------- kubectl
def kubectl():
    k = S.setdefault("k8s", {})
    a = ARGS
    if a[:2] == ["config", "get-contexts"]:
        out(*S["contexts"]) if S["contexts"] else out()
    if a[:2] == ["config", "view"]:
        out("arn:aws:eks:us-east-1:cluster/photo-gallery")
    if a[:2] == ["config", "delete-context"]:
        S["contexts"].remove(a[2]); save(); out()
    if a[:2] in (["config", "delete-cluster"], ["config", "unset"]):
        out()
    if "--context" in a:
        if a[a.index("--context") + 1] not in S["contexts"]:
            sys.stderr.write("error: context was not found\n"); sys.exit(1)
        if S.get("cluster") is None:
            sys.stderr.write("Unable to connect to the server\n"); sys.exit(1)
        if "kafka,kafkanodepool,kafkatopic,kafkauser" in a:
            if k.get("fail_strimzi"):
                sys.stderr.write("error: timed out waiting for the condition\n"); sys.exit(1)
            log("delete"); out()
        if "get" in a and "svc" in a:
            out(" ".join(k.get("lb_services", [])))
        if "delete" in a and "svc" in a:
            k["lb_services"] = []; S["tagged_lbs"] = []; save(); log("delete"); out()
        if "delete" in a and "namespace" in a:
            if k.get("fail_namespace"):
                sys.stderr.write("error: timed out waiting for the condition on namespaces/photo-gallery\n"); sys.exit(1)
            log("delete"); out()
    sys.stderr.write(f"fake kubectl: unexpected call {a}\n")
    sys.exit(99)


{"aws": aws, "eksctl": eksctl, "kubectl": kubectl}[TOOL]()
