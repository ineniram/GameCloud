data "archive_file" "janitor" {
  type        = "zip"
  source_file = "${path.module}/janitor.py"
  output_path = "${path.root}/.terraform/gamecloud-janitor.zip"
}
resource "aws_iam_role" "janitor" {
  name                 = "${var.deployment}-janitor"
  permissions_boundary = "arn:aws:iam::${local.account}:policy/${var.deployment}-janitor-boundary"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "sts:AssumeRole", Principal = { Service = "lambda.amazonaws.com" } }]
  })
  tags = local.tags
}
resource "aws_cloudwatch_log_group" "janitor" {
  name              = "/aws/lambda/${var.deployment}-janitor"
  retention_in_days = 7
  tags              = local.tags
}

resource "aws_iam_role_policy" "janitor" {
  name = "expire-game-leases"
  role = aws_iam_role.janitor.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect    = "Allow", Action = "ec2:DescribeInstances", Resource = "*"
        Condition = { StringEquals = { "aws:RequestedRegion" = local.region } }
      },
      {
        Effect    = "Allow", Action = "ec2:TerminateInstances", Resource = "${local.ec2}:instance/*"
        Condition = { StringEquals = local.mutation_tags }
      },
      {
        Effect   = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.janitor.arn}:*"
      }
    ]
  })
}
resource "aws_lambda_function" "janitor" {
  function_name    = "${var.deployment}-janitor"
  role             = aws_iam_role.janitor.arn
  filename         = data.archive_file.janitor.output_path
  source_code_hash = data.archive_file.janitor.output_base64sha256
  runtime          = "python3.13"
  handler          = "janitor.handler"
  timeout          = 30
  memory_size      = 128
  environment {
    variables = {
      DEPLOYMENT        = var.deployment
      LEASE_MAX_MINUTES = tostring(var.lease_max_minutes)
    }
  }
  depends_on = [aws_iam_role_policy.janitor]
  tags       = local.tags
}
resource "aws_cloudwatch_event_rule" "lease" {
  name                = "${var.deployment}-lease"
  schedule_expression = "rate(1 minute)"
  tags                = local.tags
}
resource "aws_cloudwatch_event_target" "lease" {
  rule = aws_cloudwatch_event_rule.lease.name
  arn  = aws_lambda_function.janitor.arn
  retry_policy {
    maximum_event_age_in_seconds = 60
    maximum_retry_attempts       = 0
  }
}
resource "aws_lambda_permission" "events" {
  statement_id  = "AllowScheduledLeaseCleanup"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.janitor.function_name
  principal     = "events.amazonaws.com"
  source_arn    = aws_cloudwatch_event_rule.lease.arn
}
