variable "deployment" {
  type = string
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{2,30}$", var.deployment))
    error_message = "Use a lowercase deployment name 3 to 31 characters long."
  }
}
variable "ami_id" {
  type = string
  validation {
    condition     = can(regex("^ami-[0-9a-f]{17}$", var.ami_id))
    error_message = "Supply an Amazon Linux 2023 x86_64 AMI ID."
  }
}
variable "operator_role_arn" {
  type = string
  validation {
    condition     = can(regex("^arn:aws:iam::[0-9]{12}:role/.+$", var.operator_role_arn))
    error_message = "Supply a trusted operator IAM role ARN."
  }
}
variable "allowed_ipv4_cidrs" {
  type = set(string)
  validation {
    condition = length(var.allowed_ipv4_cidrs) > 0 && alltrue([
      for cidr in var.allowed_ipv4_cidrs : can(cidrnetmask(cidr)) && can(regex("/(2[4-9]|3[0-2])$", cidr))
    ])
    error_message = "Provide explicit client and management IPv4 CIDRs with a /24 through /32 prefix."
  }
}

variable "backup_object_days" {
  type = number
  validation {
    condition     = var.backup_object_days >= 2 && var.backup_object_days <= 730
    error_message = "Choose an S3 current object retention between 2 and 730 days."
  }
}
variable "backup_version_days" {
  type = number
  validation {
    condition     = var.backup_version_days >= 1 && var.backup_version_days <= 90
    error_message = "Choose a noncurrent version retention between 1 and 90 days."
  }
}

variable "lease_max_minutes" {
  type    = number
  default = 240
  validation {
    condition     = var.lease_max_minutes >= 15 && var.lease_max_minutes <= 240 && floor(var.lease_max_minutes) == var.lease_max_minutes
    error_message = "The instance age limit must be a whole number from 15 to 240 minutes."
  }
}
