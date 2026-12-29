resource "aws_iam_role" "guest" {
  name                 = "${var.deployment}-guest"
  permissions_boundary = "arn:aws:iam::${local.account}:policy/${var.deployment}-guest-boundary"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "sts:AssumeRole", Principal = { Service = "ec2.amazonaws.com" } }]
  })
  tags = local.tags
}

resource "aws_iam_instance_profile" "guest" {
  name = "${var.deployment}-guest"
  role = aws_iam_role.guest.name
  tags = local.tags
}

resource "aws_iam_role" "controller" {
  name                 = "${var.deployment}-controller"
  permissions_boundary = "arn:aws:iam::${local.account}:policy/${var.deployment}-controller-boundary"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "sts:AssumeRole", Principal = { AWS = var.operator_principal_arn } }]
  })
  tags = local.tags
}

locals {
  mutation_tags = {
    "ec2:ResourceTag/ManagedBy"           = "GameCloud"
    "ec2:ResourceTag/GameCloudDeployment" = var.deployment
  }
  creation_tags = {
    "aws:RequestTag/ManagedBy"           = "GameCloud"
    "aws:RequestTag/GameCloudDeployment" = var.deployment
  }
}

resource "aws_iam_role_policy" "controller" {
  name = "manage-game-servers"
  role = aws_iam_role.controller.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect    = "Allow", Action = "ec2:DescribeInstances", Resource = "*"
        Condition = { StringEquals = { "aws:RequestedRegion" = local.region } }
      },
      {
        Effect   = "Allow", Action = ["ec2:GetConsoleOutput", "ec2:StartInstances", "ec2:StopInstances", "ec2:TerminateInstances"]
        Resource = "${local.ec2}:instance/*", Condition = { StringEquals = local.mutation_tags }
      },
      {
        Effect = "Allow", Action = "ec2:RunInstances"
        Resource = [
          "arn:aws:ec2:${local.region}::image/${var.ami_id}",
          aws_subnet.game.arn,
          aws_security_group.game.arn,
          "${local.ec2}:network-interface/*"
        ]
      },
      {
        Effect = "Allow", Action = "ec2:RunInstances", Resource = "${local.ec2}:volume/*"
        Condition = {
          Bool          = { "ec2:Encrypted" = "true" }
          StringEquals  = { "ec2:VolumeType" = "gp3" }
          NumericEquals = { "ec2:VolumeSize" = 12 }
        }
      },
      {
        Effect = "Allow", Action = "ec2:RunInstances", Resource = "${local.ec2}:instance/*"
        Condition = {
          StringEquals = merge(local.creation_tags, {
            "ec2:InstanceType" = "t3.small", "ec2:MetadataHttpTokens" = "required"
          })
          Null = { "aws:RequestTag/GameCloudServer" = "false", "aws:RequestTag/GameCloudExpiresAt" = "false" }
        }
      },
      {
        Effect    = "Allow", Action = "ec2:CreateTags"
        Resource  = ["${local.ec2}:instance/*", "${local.ec2}:volume/*", "${local.ec2}:network-interface/*"]
        Condition = { StringEquals = merge(local.creation_tags, { "ec2:CreateAction" = "RunInstances" }) }
      },
      {
        Effect    = "Allow", Action = "iam:PassRole", Resource = aws_iam_role.guest.arn
        Condition = { StringEquals = { "iam:PassedToService" = "ec2.amazonaws.com" } }
      }
    ]
  })
}
