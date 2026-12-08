#!/usr/bin/env bash
set -euo pipefail

for cmd in aws kubectl; do
  command -v "$cmd" >/dev/null 2>&1 || {
    echo "Required command not found: $cmd" >&2
    exit 1
  }
done

: "${AWS_REGION:?Set AWS_REGION to the EKS cluster region}"
: "${CLUSTER_NAME:?Set CLUSTER_NAME to the existing EKS cluster name}"
: "${APP_HOST:?Set APP_HOST to the DNS hostname covered by your ACM certificate}"
: "${ACM_CERTIFICATE_ARN:?Set ACM_CERTIFICATE_ARN to an issued certificate in this region}"
: "${ALB_INBOUND_CIDRS:?Set ALB_INBOUND_CIDRS to comma-separated IPv4 CIDR ranges}"

if [[ ! "$AWS_REGION" =~ ^[a-z]{2}(-[a-z]+)?-[a-z]+-[0-9]+$ ]]; then
  echo "AWS_REGION does not look like a valid region name" >&2
  exit 1
fi
ALB_SCHEME="${ALB_SCHEME:-internal}"
if [[ "$ALB_SCHEME" != "internal" && "$ALB_SCHEME" != "internet-facing" ]]; then
  echo "ALB_SCHEME must be internal or internet-facing" >&2
  exit 1
fi
if [[ ! "$APP_HOST" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]]; then
  echo "APP_HOST must be a DNS hostname" >&2
  exit 1
fi
if [[ ! "$ACM_CERTIFICATE_ARN" =~ ^arn:(aws|aws-us-gov|aws-cn):acm:${AWS_REGION}:[0-9]{12}:certificate/[A-Fa-f0-9-]+$ ]]; then
  echo "ACM_CERTIFICATE_ARN must be an ACM certificate ARN in AWS_REGION" >&2
  exit 1
fi
if [[ ! "$ALB_INBOUND_CIDRS" =~ ^[0-9.,/]+$ ]]; then
  echo "ALB_INBOUND_CIDRS must contain comma-separated IPv4 CIDRs only" >&2
  exit 1
fi
if [[ "${CONFIRM_CREATE_ALB:-}" != "yes" ]]; then
  echo "This applies a Kubernetes Ingress that provisions an AWS ALB and may incur ongoing AWS charges."
  echo "Review the settings, then rerun with CONFIRM_CREATE_ALB=yes to proceed."
  exit 2
fi
if [[ "$ALB_SCHEME" == "internet-facing" && "${CONFIRM_PUBLIC_ALB:-}" != "yes" ]]; then
  echo "Internet-facing ALBs are publicly reachable subject to ALB_INBOUND_CIDRS."
  echo "Rerun with CONFIRM_PUBLIC_ALB=yes only if public exposure is intended."
  exit 2
fi

aws eks update-kubeconfig --name "$CLUSTER_NAME" --region "$AWS_REGION"
kubectl rollout status deployment/aws-load-balancer-controller \
  --namespace kube-system \
  --timeout=180s
kubectl rollout status deployment/appbff --namespace appbff --timeout=180s
kubectl get service appbff --namespace appbff >/dev/null

cat <<EOF | kubectl apply -f -
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: appbff
  namespace: appbff
  annotations:
    alb.ingress.kubernetes.io/scheme: "${ALB_SCHEME}"
    alb.ingress.kubernetes.io/target-type: "ip"
    alb.ingress.kubernetes.io/inbound-cidrs: "${ALB_INBOUND_CIDRS}"
    alb.ingress.kubernetes.io/listen-ports: '[{"HTTP":80},{"HTTPS":443}]'
    alb.ingress.kubernetes.io/certificate-arn: "${ACM_CERTIFICATE_ARN}"
    alb.ingress.kubernetes.io/ssl-redirect: "443"
    alb.ingress.kubernetes.io/backend-protocol: "HTTP"
    alb.ingress.kubernetes.io/healthcheck-protocol: "HTTP"
    alb.ingress.kubernetes.io/healthcheck-path: "/healthcheck"
    alb.ingress.kubernetes.io/success-codes: "200"
spec:
  ingressClassName: alb
  rules:
    - host: "${APP_HOST}"
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: appbff
                port:
                  number: 80
EOF

echo "Ingress applied. Waiting up to five minutes for the ALB address..."
for attempt in $(seq 1 30); do
  ALB_DNS="$(kubectl get ingress appbff --namespace appbff \
    --output 'jsonpath={.status.loadBalancer.ingress[0].hostname}' 2>/dev/null || true)"
  if [[ -n "$ALB_DNS" ]]; then
    echo "ALB is ready: ${ALB_DNS}"
    echo "Create a DNS record for ${APP_HOST} pointing to this ALB hostname."
    exit 0
  fi
  sleep 10
done

echo "The ALB address is not ready yet. Check the Ingress and controller logs:" >&2
echo "  kubectl describe ingress appbff -n appbff" >&2
echo "  kubectl logs -n kube-system deployment/aws-load-balancer-controller" >&2
exit 1
