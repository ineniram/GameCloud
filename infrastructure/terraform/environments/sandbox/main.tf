terraform {
  required_version = ">= 1.8, < 2.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    archive = {
      source  = "hashicorp/archive"
      version = "~> 2.7"
    }
  }
}
provider "aws" {
  region = "us-east-1"
}
module "gamecloud" {
  source                 = "../../modules/foundation"
  deployment             = var.deployment
  ami_id                 = var.ami_id
  operator_principal_arn = var.operator_principal_arn
  allowed_ipv4_cidrs     = var.allowed_ipv4_cidrs
  backup_object_days     = var.backup_object_days
  backup_version_days    = var.backup_version_days
  lease_max_minutes      = var.lease_max_minutes
}

variable "deployment" {
  type    = string
  default = "gamecloud-sandbox"
}
variable "ami_id" { type = string }
variable "operator_principal_arn" { type = string }
variable "allowed_ipv4_cidrs" { type = set(string) }

output "backend_config" { value = module.gamecloud.backend_config }
output "controller_role_arn" { value = module.gamecloud.controller_role_arn }

variable "backup_object_days" {
  type    = number
  default = 30
}
variable "backup_version_days" {
  type    = number
  default = 7
}

variable "lease_max_minutes" {
  type    = number
  default = 240
}
