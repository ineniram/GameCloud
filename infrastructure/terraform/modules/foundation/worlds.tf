resource "aws_s3_bucket" "worlds" {
  bucket        = "${var.deployment}-${local.account}-worlds"
  force_destroy = false
  tags          = local.tags
}

resource "aws_s3_bucket_public_access_block" "worlds" {
  bucket                  = aws_s3_bucket.worlds.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "worlds" {
  bucket = aws_s3_bucket.worlds.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "worlds" {
  bucket = aws_s3_bucket.worlds.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_versioning" "worlds" {
  bucket = aws_s3_bucket.worlds.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "worlds" {
  bucket     = aws_s3_bucket.worlds.id
  depends_on = [aws_s3_bucket_versioning.worlds]
  rule {
    id     = "backup-expiration"
    status = "Enabled"
    filter {
      prefix = "worlds/"
    }
    expiration {
      days = var.backup_object_days
    }
    noncurrent_version_expiration {
      noncurrent_days = var.backup_version_days
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
  rule {
    id     = "expired-markers"
    status = "Enabled"
    filter {
      prefix = "worlds/"
    }
    expiration {
      expired_object_delete_marker = true
    }
  }
}

resource "aws_s3_bucket_policy" "worlds" {
  bucket = aws_s3_bucket.worlds.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect    = "Deny", Principal = "*", Action = "s3:*"
        Resource  = [aws_s3_bucket.worlds.arn, "${aws_s3_bucket.worlds.arn}/*"]
        Condition = { Bool = { "aws:SecureTransport" = "false" } }
      },
      {
        Effect    = "Deny", Principal = "*", Action = ["s3:GetObject", "s3:PutObject"]
        Resource  = "${aws_s3_bucket.worlds.arn}/worlds/*"
        Condition = { NumericGreaterThan = { "s3:signatureAge" = "480000" } }
      }
    ]
  })
}

resource "aws_ssm_document" "world" {
  name            = "${var.deployment}-world"
  document_type   = "Command"
  document_format = "JSON"
  tags            = local.tags
  content = jsonencode({
    schemaVersion = "2.2"
    description   = "Run one fixed GameCloud world operation"
    parameters = {
      Action = {
        type          = "String", interpolationType = "ENV_VAR"
        allowedValues = ["capture", "upload", "restore", "start", "idleClose", "idleRelease"]
      }
      Payload = {
        type           = "String", interpolationType = "ENV_VAR"
        minChars       = 4
        maxChars       = 12000
        allowedPattern = "^[A-Za-z0-9+/=]+$"
      }
    }
    mainSteps = [{
      action = "aws:runShellScript", name = "gamecloudWorld"
      inputs = {
        timeoutSeconds = "300"
        runCommand = [
          "test -x /var/lib/gamecloud/world-agent || exit 75",
          "exec /var/lib/gamecloud/world-agent \"$SSM_Action\" \"$SSM_Payload\""
        ]
      }
    }]
  })
}

resource "aws_ssm_document" "world_marker" {
  name            = "${var.deployment}-world-marker"
  document_type   = "Command"
  document_format = "JSON"
  tags            = local.tags
  content = jsonencode({
    schemaVersion = "2.2"
    description   = "Place or verify one fixed GameCloud recovery marker"
    parameters = {
      Action = {
        type          = "String", interpolationType = "ENV_VAR"
        allowedValues = ["put", "check"]
      }
    }
    mainSteps = [{
      action = "aws:runShellScript", name = "gamecloudWorldMarker"
      inputs = {
        timeoutSeconds = "30"
        runCommand = [
          "set -eu",
          "case \"$SSM_Action\" in",
          "  put) docker exec gamecloud-minecraft rcon-cli 'forceload add 0 0' >/dev/null; docker exec gamecloud-minecraft rcon-cli 'setblock 0 100 0 minecraft:emerald_block' | grep -F 'Changed' >/dev/null ;;",
          "  check) docker exec gamecloud-minecraft rcon-cli 'forceload add 0 0' >/dev/null; docker exec gamecloud-minecraft rcon-cli 'execute if block 0 100 0 minecraft:emerald_block' | grep -F 'Test passed' ;;",
          "  *) exit 2 ;;",
          "esac"
        ]
      }
    }]
  })
}

resource "aws_iam_role_policy" "guest_world_transport" {
  name = "world-agent-transport"
  role = aws_iam_role.guest.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow", Resource = "*"
      Action = [
        "ssm:UpdateInstanceInformation",
        "ssmmessages:CreateControlChannel",
        "ssmmessages:CreateDataChannel",
        "ssmmessages:OpenControlChannel",
        "ssmmessages:OpenDataChannel"
      ]
      Condition = { StringEquals = { "aws:RequestedRegion" = local.region } }
    }]
  })
}

resource "aws_iam_role_policy" "controller_worlds" {
  name = "managed-world-backups"
  role = aws_iam_role.controller.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect    = "Allow", Action = "s3:ListBucket"
        Resource  = aws_s3_bucket.worlds.arn
        Condition = { StringLike = { "s3:prefix" = "worlds/*" } }
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
        Resource = "${aws_s3_bucket.worlds.arn}/worlds/*"
      },
      {
        Effect   = "Allow", Action = "ssm:SendCommand"
        Resource = [aws_ssm_document.world.arn, aws_ssm_document.world_marker.arn]
      },
      {
        Effect   = "Allow", Action = "ssm:SendCommand"
        Resource = "${local.ec2}:instance/*"
        Condition = { StringEquals = {
          "ssm:resourceTag/ManagedBy"           = "GameCloud"
          "ssm:resourceTag/GameCloudDeployment" = var.deployment
        } }
      },
      {
        Effect    = "Allow", Action = "ssm:GetCommandInvocation", Resource = "*"
        Condition = { StringEquals = { "aws:RequestedRegion" = local.region } }
      }
    ]
  })
}
