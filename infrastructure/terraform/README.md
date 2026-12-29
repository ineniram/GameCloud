# AWS sandbox runbook

This runbook describes a controlled test that requires explicit approval. The repository defaults to AWS disabled. Initialization and validation below download provider plugins and check the configuration locally.

## Validate locally

~~~bash
terraform fmt -check -recursive infrastructure/terraform
cd infrastructure/terraform/environments/sandbox
terraform init -backend=false -input=false
terraform validate
~~~

## Proposed live test

Use an existing isolated AWS account and one deployment in **us-east-1**. Reserve a 30-minute test window and set GAMECLOUD_AWS_MAX_SERVERS=1 and GAMECLOUD_AWS_LIFETIME_MINUTES=25. Create a single Linux t3.small with a 1 GiB game heap, encrypted 12 GiB gp3 root disk, and one ephemeral public IPv4 address. The controller policy permits t3.small only. Allow inbound TCP 25565 only from the operator's Minecraft client and management backend public egress IPv4 /32 CIDRs. A shared public subnet uses an Internet Gateway and HTTPS egress so the instance can download packages and Minecraft. The subnet assigns public IPv4 only when requested by the SDK. SSH, Docker remote API, RCON, and management HTTP are not published.

Terraform creates one VPC, subnet, Internet Gateway, route table and association, and security group with ingress and egress rules. It also creates the controller, guest, and janitor IAM roles, the guest instance profile, four inline role policies, one Lambda with its seven-day CloudWatch log group, and an EventBridge rule, target, and Lambda invocation permission. EC2 dynamically creates the instance, root disk, and its network interface. Terraform also creates the private versioned S3 backup bucket and fixed Systems Manager command document. AWS creates default VPC network components automatically. No NAT gateway, managed database, or persistent public IP is required.

### Cost estimate

See the [itemized Phase 6 estimate](#estimated-us-east-1-charges). If your sandbox uses AWS Budgets, configure an actual-cost email alert and allow for reporting delays. [AWS Budgets documentation](https://docs.aws.amazon.com/cost-management/latest/userguide/bcm-lite-view-budget.html)

### Access and prerequisites

Use an existing sandbox account and short-lived federated credentials. The infrastructure administrator needs read, create, tag, update, and delete permissions for the exact Terraform EC2 network resources, IAM roles, policies and profile, CloudWatch Logs group, Lambda function and permission, EventBridge rule and target, S3 bucket configuration, and SSM document, plus sts:GetCallerIdentity. The Terraform operator needs iam:PassRole for the janitor Lambda execution role. Scope these permissions to the sandbox account, region, resources, and naming prefix where each service permits it. Keep sandbox Terraform state in a protected workspace. The checked-in example uses local state and excludes state files from Git.

The trusted operator role in the example needs sts:AssumeRole on the Terraform-created controller role. That controller role can describe EC2 in the allowlisted region, run the allowlisted instance types using the specified AMI and network, apply the required ownership tags only on instance creation, pass only the sandbox guest role to EC2, and read or mutate only its tagged instances. The guest has only SSM agent transport permissions and no direct bucket operations. The janitor role can describe instances and terminate only instances with the matching ownership tags. Select a verified Amazon Linux 2023 x86_64 AMI in us-east-1 with /dev/xvda as its root device. Use the standard regional EBS key for the initial test.

With read-only `ssm:GetParameter` and `ec2:DescribeImages` access, resolve the current Amazon-published image and pin the resulting ID in Terraform. Confirm the architecture, root device, and Amazon ownership. [Amazon Linux 2023 image selection](https://docs.aws.amazon.com/linux/al2023/ug/ec2.html)

~~~bash
AMI=$(aws ssm get-parameter --profile gamecloud-sandbox --region us-east-1 \
  --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 \
  --query Parameter.Value --output text)
aws ec2 describe-images --profile gamecloud-sandbox --region us-east-1 \
  --owners amazon --image-ids "$AMI" --query 'Images[].[ImageId,Architecture,RootDeviceName,State]'
~~~


### Foundation deployment

1. Copy `terraform.tfvars.example` to `terraform.tfvars`. Set the actual AMI ID, trusted operator principal ARN, unique deployment name, and explicit public IPv4 CIDRs.
2. In the sandbox directory, run `terraform init` and then `terraform plan -out=gamecloud.tfplan`. Review the saved plan using `terraform show gamecloud.tfplan`. Apply only after provisioning approval using `terraform apply gamecloud.tfplan`.
3. Read `terraform output -json backend_config` and `terraform output -raw controller_role_arn`. Put only the nonsecret backend settings in the local configuration. Keep credentials separate and follow the [controlled execution](#execute-after-approval) and [teardown](#teardown-commands-for-the-approved-deployment) steps below.

## Phase 3 storage lifecycle

Use the Terraform outputs for GAMECLOUD_WORLD_BUCKET and GAMECLOUD_WORLD_COMMAND_DOCUMENT. Before an approved sandbox apply, confirm the instance has an SSM agent that supports command parameter ENV_VAR interpolation. The selected Amazon Linux image and the bootstrap require HTTPS access to package repositories, S3, and Systems Manager.

The private bucket uses SSE-S3, blocked public access, TLS-only transport, bucket-owner-enforced ownership, versioning, and a limited controller prefix policy. The controller uses SSM only for one named document and deployment-tagged instances. An authorized guest receives a short-lived signed URL for exactly one key and operation. Treat SSM command history as sensitive until URL expiry. S3 object and noncurrent retention default to 30 and 7 days respectively. Keep object expiration longer than application retention.

Storage, S3 API operations, and any data transfer are billed separately from EC2. For planning, S3 Standard at roughly $0.023 per GB-month would put 2 GiB of current archives at roughly $0.05 per month before requests, versions, or transfer. Review current [S3 pricing](https://aws.amazon.com/s3/pricing/) and compare logical dashboard usage with actual billed versions.

Before an approved full teardown, decide whether to retain or export the backups. The bucket has force_destroy disabled deliberately. After deleting any unwanted recovery points, list versions with aws s3api list-object-versions for the exact saved bucket name. After explicit confirmation, remove the reviewed object versions and delete markers using aws s3api delete-object with both --key and --version-id. Repeat the list and verify both Versions and DeleteMarkers are empty. Then continue with the [reviewed Terraform destroy plan](#teardown-commands-for-the-approved-deployment). If preserving the bucket, retain and protect its Terraform state and application metadata, and continue monitoring storage charges.

## Phase 4 idle lifecycle

The SSM document also permits fixed idle admission close and release actions. A separate test document accepts only `put` or `check` and uses fixed RCON commands at block coordinate `0 100 0` for the emerald recovery marker; it does not accept arbitrary commands or expose RCON on the network. New EC2 generations install the admission script and support automatic stop or replacement. Existing older guests remain manually manageable and fail the gate closed to automation. Approved sandbox validation should cover stop, resume, termination with retained S3 backup, a new generation restoring before readiness, and lease expiry independent of the backend. Update the deployment's estimate for every new runtime. GameCloud never queries AWS Billing for the usage dashboard.

## Phase 6 approval gate

AWS CLI v2 is installed locally. Root MFA and an AWS Free account plan were verified, and a local-development IAM user was created. Its first sign-in, MFA, scoped operator permissions, and temporary CLI profile are pending. Live evidence and the account-specific Terraform plan remain pending. Keep AWS disabled until the account and exact plan have been reviewed and provisioning has been explicitly approved.

### Set up access on macOS

1. Install AWS CLI v2 using the official macOS installer. Open a new Terminal and run `aws --version`. [AWS CLI installation](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)
2. Ask your AWS administrator for the IAM Identity Center sign-in URL, its directory region, and an assigned role in an existing sandbox account. The directory region may differ from the test region. If your organization uses another identity provider, use its temporary CLI login flow with a sandbox role.
3. Run these commands and confirm the returned account and role locally. Use MFA where available. Keep tokens and keys out of chat, Git, and project files. Use a federated role rather than the account root user. [IAM Identity Center setup](https://docs.aws.amazon.com/cli/latest/userguide/cli-configure-sso.html)

~~~bash
aws configure sso --profile gamecloud-sandbox
aws sso login --profile gamecloud-sandbox
aws sts get-caller-identity --profile gamecloud-sandbox --region us-east-1
~~~

For a standalone AWS Free account, keep the account outside AWS Organizations. A standalone IAM Identity Center instance can assign supported applications but lacks AWS account permission sets. Use the dedicated non-root IAM user, MFA, and browser-based `aws login --profile gamecloud-sandbox --region us-east-1` with `SignInLocalDevelopmentAccess` instead. Separate the read-only plan role from controller and deployment access. Confirm the account and non-root principal with STS before planning. [IAM Identity Center capabilities](https://docs.aws.amazon.com/singlesignon/latest/userguide/identity-center-instances.html) · [AWS CLI browser sign-in](https://docs.aws.amazon.com/cli/latest/userguide/cli-configure-sign-in.html)

### Resources, limits, and permissions

- Use one fresh, uniquely named sandbox deployment in us-east-1. Allow TCP 25565 only from verified IPv4 /32s for the Minecraft client and backend egress. Use one VPC, one subnet, one internet gateway, one route table and association, one game security group, one ingress rule per CIDR, and one HTTPS egress rule. AWS also supplies default network components in the VPC.
- Create one private S3 bucket with six bucket configurations (public access block, ownership, encryption, versioning, lifecycle, and bucket policy), two SSM documents, three IAM roles with four inline policies, and one guest instance profile. Create one Lambda, its log group, one scheduled EventBridge rule and target, and one rule-scoped Lambda invocation permission. Three managed role-boundary policies must be created separately in the root console before apply; the deployment identity cannot create or edit them.
- Use one logical server, one EC2 instance at a time, and at most two EC2 launches total (generation 0 and one replacement, generation 1). Each instance has one encrypted 12 GiB gp3 volume and one ENI that delete at termination, and one ephemeral public IPv4 that AWS releases. Use T3 Standard credits. No NAT gateway, EIP, snapshots, paid AMI, or custom KMS key is planned.
- Set `GAMECLOUD_AWS_MAX_SERVERS=1`, `GAMECLOUD_AWS_MAX_RECOVERY_GENERATION=1`, and `GAMECLOUD_AWS_LIFETIME_MINUTES=25`. Set Terraform `lease_max_minutes=28`; the janitor checks once per minute, accepts no delayed event retries, and has a 30-second invocation timeout, leaving headroom before the 30-minute cutoff during normal AWS delivery. Use a 1 GiB vanilla heap, 1.5 GiB container cap, allowlisted player, at most four configured players, and a small world. The host has nominally 512 MiB outside the container. Monitor host and JVM behavior. Disable idle replacement and scheduled backups during the drill. Set `GAMECLOUD_WORLD_MAX_BACKUPS=2`, `GAMECLOUD_WORLD_MAX_BYTES=67108864`, and `GAMECLOUD_WORLD_MAX_ARCHIVE_BYTES=33554432`. Take one manual recovery point and watch aggregate transfers against the 0.25 GB planning allowance. A failed memory check ends the run. Switching to t3.medium requires a revised estimate and approval.
- The deployment permission proposal requires the three matching role boundaries, allows `iam:PassRole` only for the janitor role to Lambda, and does not grant the controller-role assumption at the same time. After foundation apply and janitor preflight, remove the deployment policy and attach a separate policy granting only `sts:AssumeRole` on the controller role. Add object-version cleanup permission separately when teardown is approved. Keep Terraform, emergency teardown, and billing access on the operator rather than the application.
- The deployable controller policy permits regional EC2 discovery, scoped RunInstances and creation tagging, guest-only PassRole, and tag-limited EC2 start/stop/terminate and console reads. EBS policy restricts launches to encrypted 12 GiB gp3. World controls grant prefix-scoped S3 access, one SSM document plus tagged targets, and regional invocation reads. The instance role receives SSM transport and short-lived scoped transfer URLs. The janitor can discover instances, terminate only matching managed instances, and write its own log streams. Review the real plan and policy documents before use.
- Application quotas and the recovery generation cap govern GameCloud's worker and database, not someone using the controller credentials directly. Use a single private local stack, create only the approved server, and keep the controller credentials inside that stack. Setup and teardown are outside the runtime window. The application and guest lease expire after 25 minutes. The independent janitor has a 28-minute launch-age fallback and polls every minute. AWS service or delivery outages can still delay scheduled cleanup, so monitor the instance and retain manual termination access. Billing alerts can also lag.

### Estimated us-east-1 charges

| Item | Assumption | Estimate |
| --- | --- | ---: |
| Linux t3.small | $0.0209/hour × 0.5 total instance-hours | $0.01045 |
| Public IPv4 | $0.005/hour × 0.5 total address-hours | $0.00250 |
| gp3 | 12 GiB at $0.08/GiB-month, 30 minutes | $0.00066 |
| S3 Standard | Up to 0.25 GB across objects and versions for one hour | $0.00001 |
| S3 API requests | 100 writes/lists at $0.005/1,000 and 200 reads at $0.0004/1,000 | $0.00058 |
| Janitor Lambda | Up to 35 invocations, 128 MiB and 30 seconds each | $0.0022 |
| EventBridge and CloudWatch | One scheduled rule, allow up to $0.001 for events and about $0.005 for up to 10 MB of log ingestion plus brief retention | $0.006 |
| Internet transfer | Up to 0.25 GB at an illustrative $0.09/GB before allowances | $0.02250 |
| VPC foundation, IAM, regional SSM standard operations | No separate usage charge expected for the listed configuration | $0 |
| **Total** | Rounded planning estimate before free tier and tax | **about $0.045** |

Allow **$0.05–$0.10** for the planned drill and prompt teardown. Recheck regional rates and account-specific charges before apply. This is a planning allowance. [EC2](https://aws.amazon.com/ec2/instance-types/t3/) · [EBS](https://aws.amazon.com/ebs/pricing/) · [IPv4](https://aws.amazon.com/vpc/pricing/) · [S3](https://aws.amazon.com/s3/pricing/) · [Lambda](https://aws.amazon.com/lambda/pricing/) · [EventBridge](https://aws.amazon.com/eventbridge/pricing/) · [CloudWatch](https://aws.amazon.com/cloudwatch/pricing/) · [SSM](https://aws.amazon.com/systems-manager/pricing/) · [EC2 on-demand data transfer](https://aws.amazon.com/ec2/pricing/on-demand/)

### Execute after approval

1. Follow the foundation steps above. Keep the exact bucket, subnet, security group, AMI, and deployment IDs. Confirm the identity and approved account before plan, apply, or teardown. Allow S3 bucket versioning to propagate before writing the drill backup. Record the 30-minute deadline immediately before the first EC2 start. Reserve the final five minutes for shutdown and the start of foundation teardown. Continue verifying teardown immediately after the cutoff if AWS deletion takes longer.
2. Configure an AWS CLI role profile named `gamecloud-controller` with the output controller role ARN and `source_profile=gamecloud-sandbox`. In a private shell with tracing off, launch the Compose override from a subshell using the commands below. Check that the profile resolves to the controller and the session outlasts the drill. Keep the operator profile available independently for emergency shutdown. [AWS CLI credential export](https://docs.aws.amazon.com/cli/latest/reference/configure/export-credentials.html)
3. Start the original through GameCloud. Record request time, EC2 ID and launch time, guest bootstrap completion, verified public-port Minecraft readiness, and authorized player join. Check exact rules, metadata, ENI, encryption, bucket security and scoped SSM access. Write an identifiable world marker as the authorized player, then take one verified S3 backup. Record key, checksum match, size and upload timing without retaining URLs.
4. Run two replicas against the same database. Interrupt the worker holding a durable operation claim and verify one accepted checkpoint, successful claim takeover, and one original instance. Restart the worker. Use the operator profile to terminate the recorded original ID while the application is online. Record confirmation of termination and enable one automatic recovery attempt. Watch that the second generation carries the same lease deadline. Confirm S3 restore and checksum completion before Minecraft readiness, join and verify the marker, and record restore and recovery timing. Skip optional lease testing if it would consume the cleanup window.
5. If time permits, stop the application backends and observe the guest or janitor terminate the remaining instance at the original deadline. Otherwise stop the backends and terminate manually by the cutoff. Reserve time to empty the bucket and destroy the foundation. Report any residue and potential charges immediately.

Use a private subshell from the repository root for the controller launch. Use a separate disposable Compose project and a free local dashboard port. Keep these names for emergency shutdown and cleanup.

~~~bash
(
  set +x
  export COMPOSE_PROJECT_NAME=gamecloud-phase6-sandbox DASHBOARD_PORT=18626
  unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN
  controller_env=$(aws configure export-credentials --profile gamecloud-controller --format env) || exit 1
  [ -n "$controller_env" ] || exit 1
  eval "$controller_env"
  unset controller_env
  : "${AWS_SESSION_TOKEN:?Temporary session token required}"
  docker compose -f compose.yaml -f infrastructure/compose.aws.yaml up -d --build --scale backend=2
)
~~~

### Teardown commands for the approved deployment

Run from the sandbox Terraform directory using the operator profile. These commands use jq to read Terraform outputs. Save these values before destroying state. Verify the account matches the approved account, and verify the bucket ownership tag before deleting its contents.

~~~bash
export AWS_PROFILE=gamecloud-sandbox AWS_DEFAULT_REGION=us-east-1
aws sts get-caller-identity
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
DEPLOYMENT=$(terraform output -json backend_config | jq -r .GAMECLOUD_AWS_DEPLOYMENT)
BUCKET=$(terraform output -json backend_config | jq -r .GAMECLOUD_WORLD_BUCKET)
SG=$(terraform output -json backend_config | jq -r .GAMECLOUD_AWS_SECURITY_GROUP)
SUBNET=$(terraform output -json backend_config | jq -r .GAMECLOUD_AWS_SUBNET)
VPC=$(aws ec2 describe-subnets --subnet-ids "$SUBNET" --query 'Subnets[0].VpcId' --output text)
aws s3api get-bucket-tagging --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT"
~~~

If Terraform apply partially failed and outputs are missing, recover the exact deployed IDs from `terraform state list` and `terraform state show ADDRESS`. Check the approved account and region, then use the procedures below for the resources that exist.

From the repository root, stop both test backends with `docker compose -p gamecloud-phase6-sandbox stop backend`. Return to the Terraform directory. Leave the janitor running. List and review the instance IDs, then substitute only an exact, reviewed test ID. Repeat for any other confirmed test ID.

~~~bash
MANAGED='Name=tag:ManagedBy,Values=GameCloud'
TAG="Name=tag:GameCloudDeployment,Values=$DEPLOYMENT"
ACTIVE='Name=instance-state-name,Values=pending,running,stopped,stopping,shutting-down'
aws ec2 describe-instances --filters "$MANAGED" "$TAG" "$ACTIVE" --query 'Reservations[].Instances[].[InstanceId,State.Name]'
aws ec2 terminate-instances --instance-ids REVIEWED_INSTANCE_ID
aws ec2 wait instance-terminated --instance-ids REVIEWED_INSTANCE_ID
aws ec2 describe-instances --filters "$MANAGED" "$TAG" "$ACTIVE" --query 'Reservations[].Instances[].InstanceId'
aws ec2 describe-volumes --filters "$TAG" --query 'Volumes[].VolumeId'
aws ec2 describe-network-interfaces --filters "$TAG" --query 'NetworkInterfaces[].NetworkInterfaceId'
aws ec2 describe-snapshots --owner-ids self --filters "$TAG" --query 'Snapshots[].SnapshotId'
aws ec2 describe-addresses --filters "$TAG" --query 'Addresses[].AllocationId'
~~~

Check the recorded ENIs, volumes, and subnet inventory as well as tags. In the dedicated VPC, use `aws ec2 describe-network-interfaces --filters "Name=vpc-id,Values=$VPC"` to catch any untagged interface. After verifying ownership and detachment, the targeted commands for unexpected leftovers are `aws ec2 delete-volume --volume-id REVIEWED_VOLUME`, `aws ec2 delete-network-interface --network-interface-id REVIEWED_ENI`, `aws ec2 delete-snapshot --snapshot-id REVIEWED_SNAPSHOT`, and `aws ec2 release-address --allocation-id REVIEWED_EIP`. An ephemeral IPv4 disappears with its ENI. If a reviewed test volume, ENI, snapshot or EIP remains, compare exact ID, ownership, and attachment before any targeted deletion. Check unexpectedly retained resources before removing the janitor. Keep a record of all matching IDs, timestamps, and errors.

If backup deletion is approved, review the complete paginated version and multipart lists using the following commands. Delete every reviewed object version and delete marker by its exact key and version ID. Abort any reviewed multipart upload. Repeat both listings and confirm they are empty. Preserve the bucket, state, and backups if deletion approval is withheld.

~~~bash
aws s3api list-object-versions --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT"
aws s3api list-multipart-uploads --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT"
aws s3api delete-object --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT" --key 'REVIEWED_KEY' --version-id 'REVIEWED_VERSION'
aws s3api abort-multipart-upload --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT" --key 'REVIEWED_KEY' --upload-id 'REVIEWED_UPLOAD_ID'
terraform plan -destroy -out=gamecloud-destroy.tfplan
# Apply only after reviewing that the plan contains this deployment alone.
terraform apply gamecloud-destroy.tfplan
terraform state list
~~~

Repeat the tag-based EC2 queries. Verify exact shared resources are gone using the operator profile. Expect an empty result or explicit resource-not-found for each. A permission error leaves cleanup unverified.

~~~bash
aws ec2 describe-security-groups --group-ids "$SG"
aws ec2 describe-vpcs --vpc-ids "$VPC"
aws ec2 describe-subnets --subnet-ids "$SUBNET"
aws ec2 describe-internet-gateways --filters "$TAG"
aws ec2 describe-route-tables --filters "$TAG"
for role in controller guest janitor; do
  aws iam get-role --role-name "$DEPLOYMENT-$role"
done
aws iam get-instance-profile --instance-profile-name "$DEPLOYMENT-guest"
aws s3api head-bucket --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT"
aws events list-rules --name-prefix "$DEPLOYMENT-lease"
aws lambda get-function --function-name "$DEPLOYMENT-janitor"
aws logs describe-log-groups --log-group-name-prefix "/aws/lambda/$DEPLOYMENT-janitor"
aws ssm describe-document --name "$DEPLOYMENT-world"
~~~

Also confirm the reviewed Terraform VPC, subnet, routing and IAM resources are gone. At the repository root, run `docker compose -p gamecloud-phase6-sandbox down -v` after confirming the disposable project owns those volumes. This removes its local test database, archives, and container credential environment. Remove any drill-only AWS settings from the local project and clear the temporary shell credentials. Check Billing and Cost Explorer after metering catches up. Escalate any remaining resource immediately with its estimated hourly or storage charge, then finish the independent cleanup work.
