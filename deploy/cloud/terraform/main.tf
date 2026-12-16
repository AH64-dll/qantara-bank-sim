terraform {
  required_version = ">= 1.6.0"
}

locals {
  common_tags = {
    project              = "qantara-bank-sim"
    simulation           = "true"
    policy               = "ORG-1"
    chart                = "EGP-1"
    owner                = var.owner
    budget_usd_max       = tostring(var.budget_usd_max)
    expires_utc          = var.expires_utc
    cleanup_procedure    = var.cleanup_procedure
    payment_adapter      = "simulated"
    message_adapter      = "simulated"
    public_access        = "false"
  }
}

# Cloud-agnostic blueprint module documenting provisioned VPC, single-writer PostgreSQL PITR database,
# isolated WAL backup destination, private OIDC/compute tier, and explicit public/payment egress lock.
resource "null_resource" "budget_and_simulation_guard" {
  lifecycle {
    precondition {
      condition     = var.payment_adapter == "simulated" && var.message_adapter == "simulated"
      error_message = "EG01: Cloud deployments must pin simulated payment and message adapters only."
    }
    precondition {
      condition     = var.wal_archive_retention_days >= 7 && var.rpo_lost_tx == 0
      error_message = "DEPLOYMENT.md: Zero RPO PITR WAL retention must be configured (>= 7 days)."
    }
    precondition {
      condition     = !var.public_internet_exposure
      error_message = "EG01/EGYPT.md: Public internet ingress requires separate legal approval."
    }
  }

  triggers = {
    environment_label = var.environment_label
    region            = var.region
    scale_profile     = var.scale_profile
    tags_json         = jsonencode(local.common_tags)
  }
}
