# Deploy AppBff to Amazon EKS

These files deploy a containerized `AppBff` and provide scripts to install the
AWS Load Balancer Controller and create an ALB through a Kubernetes Ingress.
They do not create an EKS cluster, ACM certificate, or DNS record. The scripts
are not run automatically and require explicit confirmation before they make
AWS or Kubernetes changes.

The ALB is `internal` by default. `internet-facing` mode requires a second
explicit confirmation and a restricted inbound CIDR list. An ALB and its
traffic can incur ongoing AWS charges.

## 1. Provide upstream settings from your secrets vault

Configure your vault integration to make a Kubernetes Secret named
`appbff-upstream-config` in the `appbff` namespace, with these keys:

- `target-url`: the Fusion/Solr URL reachable from the EKS pods.
- `authkey`: a pre-encoded Base64 `username:password` value for HTTP Basic
  authentication. Do not include the `Basic ` prefix.

The deployment mounts these values read-only as files. For a manual setup, use
protected files outside the repository:

```bash
kubectl create namespace appbff
kubectl -n appbff create secret generic appbff-upstream-config \
  --from-file=target-url=/secure/path/target-url \
  --from-file=authkey=/secure/path/authkey
```

Keep the source files outside the repository and remove them after creating the
Secret. The deployment requires both keys; it will not start without them.

`JAVA_TOOL_OPTIONS` in `target.env` sets the `target.url.file` and
`target.authkey.file` JVM system properties to the mounted file paths.
`AppBff` reads the URL and Basic credential from those files at startup. The
credential itself is never placed in JVM options or logged. The URL file takes
precedence over `TARGET_URL`. The authkey file cannot be combined with the
legacy `TARGET_BASIC_AUTH_USER` / `TARGET_BASIC_AUTH_PASSWORD` environment
variables.

## Configure Java command-line options

Set `JAVA_TOOL_OPTIONS` in `target.env` to control JVM startup options for the
EKS deployment. The default is `-XX:MaxRAMPercentage=65.0`, which limits the
JVM's heap sizing based on the container memory limit. For example:

```dotenv
JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=65.0 -Dfile.encoding=UTF-8
```

Use plain JVM options without shell quotes. Kustomize publishes the value through
the `appbff-settings` ConfigMap, and Kubernetes injects it into the Java process.
Changing `target.env` changes the generated ConfigMap name and triggers a
Deployment rollout on `kubectl apply -k deploy/eks`. The same option can be
overridden with a separately managed ConfigMap if you maintain your own
deployment overlays.

## 2. Build and push the image to ECR

Set the region and cluster name, authenticate Docker to ECR, then build and push
from `java-reverse-proxy/`:

```bash
export AWS_REGION=us-west-2
export CLUSTER_NAME=your-eks-cluster
export AWS_ACCOUNT_ID="$(aws sts get-caller-identity --query Account --output text)"
export ECR_HOST="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
export IMAGE_URI="${ECR_HOST}/appbff:1"

# Run once per AWS account/region; skip if the repository already exists.
aws ecr create-repository --repository-name appbff --region "$AWS_REGION"
aws ecr get-login-password --region "$AWS_REGION" \
  | docker login --username AWS --password-stdin "$ECR_HOST"

docker build -t appbff:1 -f Dockerfile .
docker tag appbff:1 "$IMAGE_URI"
docker push "$IMAGE_URI"
```

Before applying, replace `appbff:latest` in `deployment.yaml` with `$IMAGE_URI`.

## 3. Apply to an existing EKS cluster

Create the `appbff` namespace before creating its upstream Secret or applying
these resources. The namespace is intentionally not part of the application
Kustomize bundle so a CI role can be limited to the `appbff` namespace:

```bash
kubectl create namespace appbff --dry-run=client -o yaml | kubectl apply -f -
```

Configure `kubectl` for the intended EKS cluster, then verify the selected
context before applying:

```bash
aws eks update-kubeconfig --region "$AWS_REGION" --name "$CLUSTER_NAME"
kubectl config current-context
kubectl apply -k deploy/eks
kubectl -n appbff rollout status deployment/appbff
```

## Deploy from GitLab CI to EKS

The repository-root `.gitlab-ci.yml` runs the AppBff Maven tests for branch
pipelines. On the default branch it also builds and pushes an `amd64` image to
ECR, then deploys that immutable commit-tagged image to the existing EKS cluster.
The pipeline does not create AWS resources, the namespace, the upstream Secret,
or the ALB. Complete the one-time setup below first.

### GitLab runner requirements

- Enable a Docker executor with privileged mode so the image job can use
  Docker-in-Docker.
- Use a Linux `amd64` runner. The pipeline builds an `amd64` image.
- Protect the default branch and configure the AWS role variable as a protected
  CI/CD variable if deployment must only run from protected refs.

### Configure GitLab variables

Add these CI/CD variables under **Settings → CI/CD → Variables**:

| Variable | Value |
| --- | --- |
| `AWS_ROLE_ARN` | ARN of the IAM role GitLab may assume through OIDC |
| `AWS_REGION` | Region containing the ECR repository and EKS cluster |
| `EKS_CLUSTER_NAME` | Name of the existing EKS cluster |
| `ECR_REPOSITORY` | Optional; defaults to `appbff` |

Do not add long-lived AWS access keys. The jobs request a short-lived AWS
session using GitLab's OIDC ID token. Configure the IAM role trust policy for
the GitLab OIDC provider and restrict its `sub` condition to this project and
the intended branch, for example:

```json
{
  "Effect": "Allow",
  "Principal": {
    "Federated": "arn:aws:iam::123456789012:oidc-provider/gitlab.com"
  },
  "Action": "sts:AssumeRoleWithWebIdentity",
  "Condition": {
    "StringEquals": {
      "gitlab.com:aud": "sts.amazonaws.com",
      "gitlab.com:sub": "project_path:GROUP/PROJECT:ref_type:branch:ref:main"
    }
  }
}
```

Replace the account ID, group, project, and branch with your actual values.
For GitLab Self-Managed, use its OIDC issuer and provider URL instead of
`gitlab.com`.

### Configure AWS permissions

The IAM role needs permission to authenticate and push image layers to the
existing ECR repository (`ecr:GetAuthorizationToken`,
`ecr:BatchCheckLayerAvailability`, `ecr:InitiateLayerUpload`,
`ecr:UploadLayerPart`, `ecr:CompleteLayerUpload`, and `ecr:PutImage`), and
`eks:DescribeCluster` for the target cluster. Create the ECR repository once
before running the pipeline:

```bash
aws ecr create-repository --repository-name appbff --region "$AWS_REGION"
```

Also grant the role Kubernetes access to the `appbff` namespace. Prefer an EKS
access entry associated with `AmazonEKSEditPolicy` scoped to namespace `appbff`,
or an equivalent namespace-scoped Kubernetes RBAC role. The namespace must
already exist. The pipeline does not manage Kubernetes Secrets, so create
`appbff-upstream-config` through your vault integration before the first deploy.

### Run and verify

Push to the default branch. GitLab will run tests, build and push
`<account>.dkr.ecr.<region>.amazonaws.com/appbff:<commit-sha>`, then update the
Deployment and wait for its rollout. Check **Build → Pipelines** for job output.
The pipeline prints deployment and Service status, but never prints upstream
Secret contents.

The ALB remains a separate, one-time setup. Follow [Create the ALB Ingress](#5-create-the-alb-ingress)
after the application is healthy. Subsequent default-branch commits update the
Deployment without recreating the ALB.

## 4. Install the AWS Load Balancer Controller

The controller watches Kubernetes Ingress resources and provisions the ALB.
This script uses EKS Pod Identity and installs the AWS Load Balancer Controller
Helm chart pinned to `v3.6.3`. It can create the Pod Identity Agent add-on, IAM
policy/role association, and controller deployment. Review the script before
running; your AWS identity needs permission to perform those operations.

Requirements: AWS CLI, `kubectl`, `eksctl` 0.215.0 or newer, Helm, and `curl`.
The controller's Pod Identity Agent is not supported for controller pods on
Fargate; use IRSA in that case. EKS Auto Mode manages load balancing itself and
does not use this controller installation script.

```bash
export AWS_REGION=us-west-2
export CLUSTER_NAME=your-eks-cluster
CONFIRM_INSTALL_LBC=yes \
  bash deploy/eks/scripts/install-aws-load-balancer-controller.sh
```

## 5. Create the ALB Ingress

The cluster must have two suitable subnets in different Availability Zones,
with at least eight free IP addresses per subnet. For automatic subnet
discovery, tag public subnets with `kubernetes.io/role/elb=1` and private
subnets with `kubernetes.io/role/internal-elb=1`. The ALB certificate must be
issued in ACM in the same AWS Region and cover `APP_HOST`.

Set the hostname, certificate, scheme, and IPv4 ranges allowed to connect.
Use private network CIDRs for internal access. For public access, choose
`internet-facing`, restrict the CIDRs where possible, and provide the extra
confirmation shown below:

```bash
export AWS_REGION=us-west-2
export CLUSTER_NAME=your-eks-cluster
export APP_HOST=search.example.com
export ACM_CERTIFICATE_ARN=arn:aws:acm:us-west-2:123456789012:certificate/replace-me
export ALB_SCHEME=internal
export ALB_INBOUND_CIDRS=10.0.0.0/8

CONFIRM_CREATE_ALB=yes \
  bash deploy/eks/scripts/create-appbff-alb.sh
```

For internet-facing access, change `ALB_SCHEME` to `internet-facing` and
explicitly confirm public exposure:

```bash
export ALB_SCHEME=internet-facing
export ALB_INBOUND_CIDRS=203.0.113.10/32
CONFIRM_CREATE_ALB=yes CONFIRM_PUBLIC_ALB=yes \
  bash deploy/eks/scripts/create-appbff-alb.sh
```

The script creates an HTTPS listener on port 443, redirects HTTP on port 80 to
HTTPS, routes `APP_HOST` to the `appbff` service, and uses `/healthcheck` for
ALB health checks. It waits for the ALB hostname, then prints it. Add a Route 53
Alias or other DNS record from `APP_HOST` to that hostname.

The `allowedMethods` array in `allowed.json` controls which methods the BFF
accepts. The default includes `GET`, `POST`, `DELETE`, and `OPTIONS`; the CORS
preflight method list comes from the separate `cors.allowMethods` array. The
deployment does not set `PROXY_DISABLED_METHODS`; if you add that environment
variable, it further restricts the JSON method allowlist.

Check status and controller logs if provisioning does not complete:

```bash
kubectl get ingress appbff -n appbff
kubectl describe ingress appbff -n appbff
kubectl logs -n kube-system deployment/aws-load-balancer-controller
```

Delete the Ingress when you no longer need the ALB; the controller then removes
the load balancer and related resources:

```bash
kubectl delete ingress appbff -n appbff
```

## Internal service check

Before creating the ALB, or while debugging, test the ClusterIP service locally:

```bash
kubectl -n appbff port-forward service/appbff 8080:80
curl http://localhost:8080/healthcheck
```

`allowed.json` is copied into the image at build time. Its
`allowedPathPrefixes` array restricts client-facing paths; the default permits
`/select` and paths below it. An empty array disables path filtering.
`/healthz` and `/healthcheck` stay available for probes. The incoming client
path is appended to the `TARGET_URL` base path.
The `forwardedRequestHeaders` array separately controls which client headers
reach Fusion/SOLR; it is not the same as `cors.allowHeaders`, which only affects
browser preflight. Rebuild and redeploy the image after changing path prefixes,
request headers, query rules, limits, or CORS settings. For a
browser-based client, replace the default `allowOrigins: ["*"]` with the exact
origins that should be permitted.

AWS references:

- [Install AWS Load Balancer Controller with Helm](https://docs.aws.amazon.com/eks/latest/userguide/lbc-helm.html)
- [Route application and HTTP traffic with Application Load Balancers](https://docs.aws.amazon.com/eks/latest/userguide/alb-ingress.html)
- [AWS Load Balancer Controller Ingress annotations](https://kubernetes-sigs.github.io/aws-load-balancer-controller/latest/guide/ingress/annotations/)
