#!/usr/bin/env bash
set -euo pipefail

for cmd in aws kubectl eksctl helm curl; do
  command -v "$cmd" >/dev/null 2>&1 || {
    echo "Required command not found: $cmd" >&2
    exit 1
  }
done

: "${AWS_REGION:?Set AWS_REGION to the EKS cluster region}"
: "${CLUSTER_NAME:?Set CLUSTER_NAME to the existing EKS cluster name}"
if [[ ! "$AWS_REGION" =~ ^[a-z]{2}(-[a-z]+)?-[a-z]+-[0-9]+$ ]]; then
  echo "AWS_REGION does not look like a valid region name" >&2
  exit 1
fi

if [[ "${CONFIRM_INSTALL_LBC:-}" != "yes" ]]; then
  echo "This installs the EKS Pod Identity Agent if needed, creates/uses IAM policy and role resources,"
  echo "creates a Pod Identity association, and installs the AWS Load Balancer Controller."
  echo "Review the script, then rerun with CONFIRM_INSTALL_LBC=yes to proceed."
  exit 2
fi

LBC_VERSION="${LBC_VERSION:-v3.6.3}"
if [[ ! "$LBC_VERSION" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "LBC_VERSION must be a release tag such as v3.6.3" >&2
  exit 1
fi

AWS_PARTITION="${AWS_PARTITION:-aws}"
case "$AWS_PARTITION" in
  aws) POLICY_FILE="iam_policy.json" ;;
  aws-us-gov) POLICY_FILE="iam_policy_us-gov.json" ;;
  aws-cn) POLICY_FILE="iam_policy_cn.json" ;;
  *)
    echo "Unsupported AWS_PARTITION: $AWS_PARTITION" >&2
    exit 1
    ;;
esac

ACCOUNT_ID="$(aws sts get-caller-identity --query Account --output text)"
POLICY_NAME="AWSLoadBalancerControllerIAMPolicy"
ROLE_NAME="AmazonEKSLoadBalancerControllerRole"
SERVICE_ACCOUNT="aws-load-balancer-controller"
POLICY_ARN="arn:${AWS_PARTITION}:iam::${ACCOUNT_ID}:policy/${POLICY_NAME}"

aws eks update-kubeconfig --name "$CLUSTER_NAME" --region "$AWS_REGION"
VPC_ID="$(aws eks describe-cluster \
  --name "$CLUSTER_NAME" \
  --region "$AWS_REGION" \
  --query 'cluster.resourcesVpcConfig.vpcId' \
  --output text)"

if ! aws eks describe-addon \
  --cluster-name "$CLUSTER_NAME" \
  --addon-name eks-pod-identity-agent \
  --region "$AWS_REGION" >/dev/null 2>&1; then
  aws eks create-addon \
    --cluster-name "$CLUSTER_NAME" \
    --addon-name eks-pod-identity-agent \
    --region "$AWS_REGION"
  aws eks wait addon-active \
    --cluster-name "$CLUSTER_NAME" \
    --addon-name eks-pod-identity-agent \
    --region "$AWS_REGION"
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
POLICY_URL="https://raw.githubusercontent.com/kubernetes-sigs/aws-load-balancer-controller/${LBC_VERSION}/docs/install/${POLICY_FILE}"
curl -fsSL "$POLICY_URL" -o "$WORK_DIR/iam_policy.json"

if aws iam get-policy --policy-arn "$POLICY_ARN" >/dev/null 2>&1; then
  echo "Reusing IAM policy $POLICY_ARN. Confirm its version matches $LBC_VERSION."
else
  aws iam create-policy \
    --policy-name "$POLICY_NAME" \
    --policy-document "file://${WORK_DIR}/iam_policy.json" >/dev/null
fi

ASSOCIATION_ID="$(aws eks list-pod-identity-associations \
  --cluster-name "$CLUSTER_NAME" \
  --namespace kube-system \
  --service-account "$SERVICE_ACCOUNT" \
  --region "$AWS_REGION" \
  --query 'associations[0].associationId' \
  --output text)"

if [[ "$ASSOCIATION_ID" == "None" || -z "$ASSOCIATION_ID" ]]; then
  ROLE_ARN="$(aws iam get-role --role-name "$ROLE_NAME" --query Role.Arn --output text 2>/dev/null || true)"
  if [[ -n "$ROLE_ARN" ]]; then
    aws iam attach-role-policy --role-name "$ROLE_NAME" --policy-arn "$POLICY_ARN"
    eksctl create podidentityassociation \
      --cluster "$CLUSTER_NAME" \
      --namespace kube-system \
      --service-account-name "$SERVICE_ACCOUNT" \
      --role-arn "$ROLE_ARN" \
      --create-service-account \
      --region "$AWS_REGION"
  else
    eksctl create podidentityassociation \
      --cluster "$CLUSTER_NAME" \
      --namespace kube-system \
      --service-account-name "$SERVICE_ACCOUNT" \
      --permission-policy-arns "$POLICY_ARN" \
      --role-name "$ROLE_NAME" \
      --create-service-account \
      --region "$AWS_REGION"
  fi
else
  echo "Reusing existing Pod Identity association $ASSOCIATION_ID."
fi

helm repo add eks https://aws.github.io/eks-charts --force-update
helm repo update eks

if helm status aws-load-balancer-controller --namespace kube-system >/dev/null 2>&1; then
  echo "AWS Load Balancer Controller Helm release already exists; leaving it unchanged."
else
  helm install aws-load-balancer-controller eks/aws-load-balancer-controller \
    --namespace kube-system \
    --version "${LBC_VERSION#v}" \
    --set-string "clusterName=${CLUSTER_NAME}" \
    --set serviceAccount.create=false \
    --set-string "serviceAccount.name=${SERVICE_ACCOUNT}" \
    --set-string "region=${AWS_REGION}" \
    --set-string "vpcId=${VPC_ID}"
fi

kubectl rollout status deployment/aws-load-balancer-controller \
  --namespace kube-system \
  --timeout=180s
echo "AWS Load Balancer Controller is ready in cluster ${CLUSTER_NAME}."
