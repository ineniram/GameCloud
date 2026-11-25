output "backend_config" {
  value = {
    GAMECLOUD_WORLD_BUCKET           = aws_s3_bucket.worlds.id
    GAMECLOUD_WORLD_COMMAND_DOCUMENT = aws_ssm_document.world.name
    GAMECLOUD_AWS_REGION             = local.region
    GAMECLOUD_AWS_DEPLOYMENT         = var.deployment
    GAMECLOUD_AWS_AMI                = var.ami_id
    GAMECLOUD_AWS_SUBNET             = aws_subnet.game.id
    GAMECLOUD_AWS_SECURITY_GROUP     = aws_security_group.game.id
    GAMECLOUD_AWS_PROFILE            = aws_iam_instance_profile.guest.name
  }
}
output "controller_role_arn" { value = aws_iam_role.controller.arn }
