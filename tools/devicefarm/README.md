# GrandVisor on physical Android phones

The first check lists free trial minutes and available public Samsung phones in Oregon. It cannot start a device with the default AWS permissions. Use a separate AWS account for testing if possible.

## Setup from a phone

1. Create an [AWS account](https://portal.aws.amazon.com/billing/signup) and enable MFA. Choose the free plan and Basic Support if offered. If AWS requires an upgrade to enable Device Farm, stop and review costs first.
2. Download [grandvisor.yaml](./grandvisor.yaml). In [CloudFormation in Oregon](https://us-west-2.console.aws.amazon.com/cloudformation/home?region=us-west-2#/stacks/create/template) choose **Create stack**, **With new resources**, **Choose an existing template**, then **Upload a template file**. Select the downloaded file.
3. Name the stack **GrandVisorLab**. Leave **EnableTests** set to **no**. Keep the branch matching the branch used for the tests. Only select **ExistingGitHubProvider** if this AWS account already trusts GitHub through IAM. The template creates a Device Farm project and an IAM role that trusts this repository's selected branch. It can also create the GitHub identity provider. Review the permissions and acknowledge IAM resource creation.
4. After **CREATE_COMPLETE**, open **Outputs**. Copy the complete **Connection** value including both braces. In [GrandVisor Actions secrets](https://github.com/cooldarshak/GrandVisor/settings/secrets/actions/new) create **AWS_DEVICE_FARM_CONNECTION** and paste this value. No AWS access keys or F1 credentials are needed.
5. Request an **inventory** check. The workflow uses temporary AWS credentials. GitHub Actions logs are public and include the balance, device model, Android version and test counts. The workflow never prints raw AWS upload URLs or publishes test APKs to GitHub.

## Operator checks

Use the candidate workflow with an explicit device_farm input. Choose **verify** to assemble ARM64 debug packages and check the Rust library, test class descriptors and generated media on GitHub without AWS access. This does not run Android tests on a phone. All three lab modes skip release signing and GitHub APK publication. For the read-only inventory check use the following command on the desired development branch.

```sh
gh workflow run grandvisor-candidate.yml --ref "$(git branch --show-current)" -f emulator_proof_only=true -f device_farm=inventory
```

**Scheduling can incur charges.** The [AWS trial](https://aws.amazon.com/device-farm/pricing/) is a one-time allowance shared by the account. AWS has no trial-only billing option for the API request. The script refuses to schedule if there are fewer than 30 available trial minutes, trial data is missing, a project run is active or this is a rerun. Another workload can consume the same balance. Checks cannot guarantee zero cost. Leave EnableTests at no until the owner has reviewed the balance and authorized running tests. To permit the test, update the stack with the existing template and change EnableTests to yes, then dispatch with device_farm=fixtures. Change it back to no afterwards.

The fixtures use one physical Samsung phone running Android 12 or later, preferring an S22 Ultra. The job has a ten-minute execution timeout. The workflow builds debug and instrumentation APKs with ARM64 Rust code. It tests staggered AVC transport, temporal AVC decoding and HEVC composition using generated content. Success requires all 16 checks on one device. The script requests deletion of the uploaded files after completion. If a job is cancelled or cleanup fails, check the AWS console for outstanding runs and uploads.

Never put a personal F1 login, session token, signing key or other sensitive data on a shared test device. [AWS explains its recording, logging and retention practices](https://docs.aws.amazon.com/devicefarm/latest/developerguide/data-protection.html). The fixture run disables video capture. It cannot qualify F1 authentication, Imola playback, protected content, a particular chipset, Android TV or long-duration playback.

To disconnect, remove the GitHub secret and delete the stack after stopping any active runs. Check dependencies before removing an identity provider used by other projects.
