variable "environment_label" {
  type    = string
  default = "SIM-CLOUD-STAGE"
}

variable "region" {
  type    = string
  default = "me-central-1"
}

variable "scale_profile" {
  type    = string
  default = "medium"
}

variable "owner" {
  type = string
}

variable "budget_usd_max" {
  type    = number
  default = 500
}

variable "expires_utc" {
  type = string
}

variable "cleanup_procedure" {
  type    = string
  default = "terraform destroy && kubectl delete ns qantara-bank-sim"
}

variable "payment_adapter" {
  type    = string
  default = "simulated"
}

variable "message_adapter" {
  type    = string
  default = "simulated"
}

variable "wal_archive_retention_days" {
  type    = number
  default = 14
}

variable "rpo_lost_tx" {
  type    = number
  default = 0
}

variable "public_internet_exposure" {
  type    = bool
  default = false
}
