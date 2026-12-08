# eksctl ClusterConfig for the ONE-TIME Phase 7-lite demonstration. Rendered by scripts/aws/20-cluster.sh into
# deploy/aws/.generated/cluster.yaml (placeholders filled from deploy/aws/config.env). Cost-relevant choices are marked COST.
apiVersion: eksctl.io/v1alpha5
kind: ClusterConfig

metadata:
  name: ${CLUSTER}
  region: ${AWS_REGION}
  version: "${K8S_VERSION}"          # COST: must be in STANDARD support ($$0.10/h); extended support is $$0.60/h
  tags:
    project: photo-gallery

availabilityZones: ["${AZ1}", "${AZ2}"]

vpc:
  nat:
    gateway: Disable                 # COST: eksctl's default is one NAT gateway ($$0.045/h + $$0.045/GB). Not needed:
                                     # nodes are in public subnets, the Lambda uses an S3 gateway endpoint.
  clusterEndpoints:
    publicAccess: true               # kubectl from the developer's machine
    privateAccess: true              # nodes talk to the API server inside the VPC
  publicAccessCIDRs: ["${MY_IP_CIDR}"]   # Kubernetes API reachable from the developer's IP only

accessConfig:
  authenticationMode: API_AND_CONFIG_MAP   # EKS access entries (CD role, scripts/aws/45-cd-access.sh) + eksctl's node mapping

# Every IAM role eksctl creates carries the permissions boundary ${BOUNDARY_ARN}
# (deploy/aws/iam/role-boundary-policy.json.tpl). The temporary operator policy only allows creating or changing
# project roles that have it, so a created role can never hold more than the boundary (no IAM, no sts:AssumeRole).
iam:
  withOIDC: true                     # IRSA
  serviceRolePermissionsBoundary: "${BOUNDARY_ARN}"
  serviceAccounts:
    - metadata:
        name: gallery-service
        namespace: photo-gallery
      roleName: ${CLUSTER}-gallery-service
      roleOnly: true                 # the ServiceAccount itself comes from deploy/k8s/eks (annotated with this role)
      permissionsBoundary: "${BOUNDARY_ARN}"
      attachPolicy:
${GALLERY_POLICY_INDENTED}
      tags:
        project: photo-gallery

managedNodeGroups:
  - name: ng-m7i-flex-large
    instanceType: m7i-flex.large     # COST: $$0.0958/h each (2 vCPU, 8 GiB). Free-tier-ELIGIBLE type (t3.medium is
                                     # not, and may be refused on the AWS Free plan); "flex" type: no T3-style surplus
                                     # CPU-credit charges. Capacity table in docs/aws-phase7-plan.md
    desiredCapacity: 2
    minSize: 2
    maxSize: 2                       # account quota: 5 On-Demand standard vCPUs, so a 3rd 2-vCPU node cannot launch
    volumeSize: 20                   # COST: GiB gp3 per node (do not keep a larger default)
    volumeType: gp3
    privateNetworking: false         # public subnets + public IPv4 (COST: $$0.005/h each); no NAT needed
    disableIMDSv1: true
    disablePodIMDS: true             # Pods cannot borrow the node role; S3 access only through IRSA
    iam:
      instanceRolePermissionsBoundary: "${BOUNDARY_ARN}"
    labels:
      project: photo-gallery
    tags:
      project: photo-gallery

# Declared explicitly only to put the boundary on the vpc-cni IRSA role eksctl creates (withOIDC); the other
# default add-ons (kube-proxy, coredns, metrics-server) are still installed by eksctl as before.
addons:
  - name: vpc-cni
    attachPolicyARNs: ["arn:aws:iam::aws:policy/AmazonEKS_CNI_Policy"]
    permissionsBoundary: "${BOUNDARY_ARN}"

cloudWatch:
  clusterLogging:
    enableTypes: []                  # COST: control-plane logging off
