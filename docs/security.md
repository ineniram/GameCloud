# GameCloud security

## Local trust boundary

GameCloud is designed for a trusted workstation with a loopback management endpoint. The dashboard can manage game containers through a mounted Docker socket. A compromised backend with socket access can control the daemon and potentially access the host. Authentication, CSRF protection, owner-filtered queries, a host allowlist, and provider ownership checks reduce application-level exposure. They do not isolate the daemon from a compromised backend.

The local stack uses a development-only database password by default. PostgreSQL stays on the Compose network. Sessions are shared through PostgreSQL and HTTP rate limits apply per backend process. If the management endpoint is exposed beyond loopback, the operator needs trusted TLS termination, secure cookie settings, and a deployment-specific review.

## Recovery and remote hosting

- The application records backup ownership, compressed size, and SHA-256 before considering a recovery point usable. The restore validates archive entries and stages the world offline. A verified backup may still miss progress after its capture.
- AWS infrastructure is opt-in. The Terraform template configures Minecraft-only ingress from approved CIDRs, IMDSv2, encrypted EBS, blocked S3 public access, S3 encryption and versioning, and separate guest, controller, and lease-janitor roles.
- The guest uses SSM for management and receives scoped expiring URLs for individual S3 transfers. Treat those URLs and SSM invocation history as sensitive. Preserve the original lease through replacement and confirm old-instance termination before starting another.
- The worker and independent janitor enforce bounded leases. Billing alerts may be delayed and cannot enforce shutdown. S3 old versions require version-aware teardown.
- Current AWS findings are from source review, local provider tests, and Terraform validation. Actual Free account eligibility, IAM enforcement, external connectivity, lease shutdown, and cleanup remain pending an approved live run.

## Publication checks

Keep populated environment files, AWS configuration and caches, private keys, Terraform state and plans, world archives, and screenshots containing real account details outside the repository. The project ignores common local credential and state files. Review the staged file list and scanner findings before the first publish. Local secret-pattern checks should be supplemented by a history scan once commits exist. Screenshots and logs from AWS should omit credentials, signed URLs, account IDs, and player connection addresses.

The repository code is licensed under MIT. Minecraft and third-party runtime images retain their own terms. Minecraft smoke tests require explicit EULA acceptance.

## Portfolio preflight findings

- The Maven dependency scan initially reported 36 advisory IDs. Version overrides on the existing Jackson, Netty, Tomcat, PostgreSQL JDBC, Log4j, and Commons Lang lines reduced that scan to two. All 67 Java tests, including the Testcontainers PostgreSQL integration tests, passed with those versions.
- The two remaining findings affect Spring MVC view-fragment SSE or implicit XSLT view rendering. GameCloud uses JSON endpoints and polling, and the application has neither of those view paths. Spring's fixed 6.2 line is enterprise-only. The open-source framework fix is in 7.0.9, which requires a separately tested Spring Boot major upgrade. [SSE advisory](https://spring.io/security/cve-2026-47890/) · [XSLT advisory](https://spring.io/security/cve-2026-47884/)
- The npm advisory scan reported zero findings. The Maven and npm checks cover their dependency graphs. Container base image packages and the test-scoped Maven graph were outside this scan.
- Common credential, signed URL, and actual AWS account ID patterns were checked across publication candidates. The Discord URL in the unit tests is a synthetic fixture. The local Git repository has no commits to scan yet. No GitHub workflow has run remotely from this repository.
