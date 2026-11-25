terraform {
  required_providers {
    aws     = { source = "hashicorp/aws" }
    archive = { source = "hashicorp/archive" }
  }
}

data "aws_caller_identity" "current" {}
data "aws_region" "current" {}

locals {
  region  = data.aws_region.current.region
  account = data.aws_caller_identity.current.account_id
  ec2     = "arn:aws:ec2:${local.region}:${local.account}"
  tags    = { Project = "GameCloud", GameCloudDeployment = var.deployment }
}

resource "aws_vpc" "game" {
  cidr_block           = "10.42.0.0/20"
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = merge(local.tags, { Name = "${var.deployment}-vpc" })
}
resource "aws_subnet" "game" {
  vpc_id                  = aws_vpc.game.id
  cidr_block              = "10.42.0.0/24"
  map_public_ip_on_launch = false
  tags                    = merge(local.tags, { Name = "${var.deployment}-game" })
}
resource "aws_internet_gateway" "game" {
  vpc_id = aws_vpc.game.id
  tags   = local.tags
}
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.game.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.game.id
  }
  tags = local.tags
}
resource "aws_route_table_association" "public" {
  subnet_id      = aws_subnet.game.id
  route_table_id = aws_route_table.public.id
}
resource "aws_security_group" "game" {
  name        = "${var.deployment}-game"
  description = "Minecraft from approved client and readiness probe networks"
  vpc_id      = aws_vpc.game.id
  tags        = local.tags
}
resource "aws_vpc_security_group_ingress_rule" "minecraft" {
  for_each          = var.allowed_ipv4_cidrs
  security_group_id = aws_security_group.game.id
  ip_protocol       = "tcp"
  from_port         = 25565
  to_port           = 25565
  cidr_ipv4         = each.value
}
resource "aws_vpc_security_group_egress_rule" "https" {
  security_group_id = aws_security_group.game.id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}
