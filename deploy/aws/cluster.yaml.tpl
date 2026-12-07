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

iam:
  withOIDC: true                     # IRSA
  serviceAccounts:
    - metadata:
        name: gallery-service
        namespace: photo-gallery
      roleName: ${CLUSTER}-gallery-service
      roleOnly: true                 # the ServiceAccount itself comes from deploy/k8s/eks (annotated with this role)
      attachPolicy:
${GALLERY_POLICY_INDENTED}
      tags:
        project: photo-gallery

managedNodeGroups:
  - name: ng-t3-medium
    instanceType: t3.medium          # COST: $$0.0416/h each; capacity table in docs/aws-phase7-plan.md
    desiredCapacity: 2
    minSize: 2
    maxSize: 3                       # fallback: eksctl scale nodegroup --nodes 3
    volumeSize: 20                   # COST: GiB gp3 per node (do not keep a larger default)
    volumeType: gp3
    privateNetworking: false         # public subnets + public IPv4 (COST: $$0.005/h each); no NAT needed
    disableIMDSv1: true
    disablePodIMDS: true             # Pods cannot borrow the node role; S3 access only through IRSA
    labels:
      project: photo-gallery
    tags:
      project: photo-gallery

cloudWatch:
  clusterLogging:
    enableTypes: []                  # COST: control-plane logging off
