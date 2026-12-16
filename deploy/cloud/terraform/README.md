# Cloud Deployment Blueprint (`deploy/cloud`)

Contains Kubernetes/Kustomize manifests (`deploy/cloud/k8s/`) and Terraform IaC definitions (`deploy/cloud/terraform/`) targeting a private single-writer simulated deployment under `ORG-1` / `EGP-1`.

- **Single-writer invariant:** `replicas: 1` + `strategy.type: Recreate` ensures at most one active `qantara-bank-server` pod writes at a time, enforced in PostgreSQL by `integration.writer_lease`.
- **Network isolation (`EG01` / `SECURITY.md`):** `NetworkPolicy` restricts pod egress strictly to `qantara-bank-sim` namespace + DNS and forbids real payment network connectivity.
- **Governance tags (`DEPLOYMENT.md` §21):** `owner`, `budget_usd_max`, `expires_utc`, `cleanup_procedure`, and `public_internet_exposure = false` are mandatory preconditions.
- **Honest status:** No cloud provider cluster or managed RDS database has been provisioned on this host (`UNPROVISIONED_ON_HOST`).
