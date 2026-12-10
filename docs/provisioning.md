# Provisioning

The agent needs to be Device Owner for full MDM capabilities. This page covers
the ways to get there and what blocks each one.

## Play Protect and the DPC allowlist

> [!IMPORTANT]
> Since late 2025, Google Play Protect enforces an **allowlist of approved device
> policy controllers**. Only a DPC that Android Enterprise has verified and
> approved may be installed during enterprise enrollment provisioning; a
> non-approved one is blocked with *"App blocked to protect your device"* and
> **provisioning cannot continue**. See
> [Approved Android Enterprise device policy controllers allowlist](https://support.google.com/work/android/answer/16694822).

Which paths this gates:

| Provisioning path | Gated? | Why |
|---|---|---|
| QR, NFC, `afw#`, zero-touch | **Yes** | The platform downloads and installs the DPC for you, and Play Protect verifies it first. |
| `adb shell dpm set-device-owner` | **No** | You install the APK yourself; nothing goes through provisioning-time verification. |

**The OpenMDM demo agent is not on the allowlist**, and has not been submitted
for approval. An independent evaluation established this with a control: on a
Samsung SM-X210 / Android 16, Google's own TestDPC 9.0.12 — served from the same
host, over the same network, on the same factory-reset device — passed Play
Protect and completed provisioning, while the byte-identical upstream v0.4.0 APK
was blocked with the non-approved-DPC message. That isolates the block to the DPC
identity: not the network, not the host, not the device, not the QR payload.

**A successful QR run is not evidence of approval.** The same APK and certificate
were accepted on one attempt and blocked on a later one. Play Protect's
antimalware verdict — the `SAFE` you may see in the logs — is a *different check*
from the Android Enterprise DPC allowlist, and passing the first says nothing
about the second.

**Your own build is a different app.** Play Protect identifies a DPC by its
signing certificate, so rebuilding from this repository with your own key is not
covered by any approval the published APK may have. Same package name, same
source commit, one cosmetic label change — still a new app to Play Protect, and
expected to be blocked.

**Getting a DPC approved** is a Google process, not an OpenMDM one, and there is
no supported way around it:

1. Verify the app complies with
   [Mobile Unwanted Software](https://developers.google.com/android/play-protect/mobile-unwanted-software)
   and is not a
   [Potentially Harmful Application](https://developers.google.com/android/play-protect/potentially-harmful-applications).
   Google calls out device financing solutions, standalone monitoring or
   eavesdropping tools, and pushing or preloading apps without explicit user
   consent as disqualifying.
2. File a
   [Play Protect appeal](https://support.google.com/googleplay/android-developer/contact/protectappeals)
   for the blocked DPC.
3. If you ship through an EMM, confirm with Android Enterprise that your DPC is
   on the allowlist.

Google publishes no review timeline, and community reports describe multi-week
round trips with repeat submissions. Plan for it before committing a fleet to a
custom DPC.

### Testing while unapproved

There is no documented developer exemption, test account, or staging channel for
an unapproved DPC — neither Google's allowlist page nor community write-ups
describe one. What remains:

| What you want to exercise | How |
|---|---|
| Device Owner APIs — policy, kiosk, commands, lock task | [ADB](#using-adb-development) on GMS hardware. Note it delivers **no** provisioning extras, so it does *not* cover the QR → admin-extras → enrollment path. |
| The full QR path, admin extras included | A **non-GMS / AOSP** device or emulator image. With no Google Play there is no Play Protect DPC check, and custom-DPC QR provisioning works as designed. |
| The full QR path on GMS hardware | Not available until the DPC is approved. |

Do not try to work around the block. It is doing its job, and an approach that
defeats it is grounds for rejection when you do apply.

## Using ADB (Development)

```bash
# The demo app; for your own app use <applicationId>/com.openmdm.agent.receiver.MDMDeviceAdminReceiver
adb shell dpm set-device-owner com.openmdm.agent/.receiver.MDMDeviceAdminReceiver
```

The device must have no accounts and no secondary users. Note that the ADB
path grants Device Owner but delivers **no provisioning extras**: the agent
has no server URL from this flow, so it uses `AgentConfig.serverUrl` (in the
demo app, `-PmdmServerUrl`, default `http://10.0.2.2:3000/mdm` for emulators)
and you enroll manually from the agent's enrollment screen.

## QR code provisioning

> [!NOTE]
> This path goes through Play Protect's DPC verification. Read
> [Play Protect and the DPC allowlist](#play-protect-and-the-dpc-allowlist)
> first — it decides whether any of the below can work on your device. Check
> the [version matrix](compatibility.md#version-matrix) too: a version-incorrect server fails
> this flow *after* Device Owner is set, which reads like a provisioning bug
> and is not one.

A factory-reset device (tap the welcome screen 6 times to launch the
scanner) provisions from a QR containing the standard Android DPC extras
plus OpenMDM configuration in the admin-extras bundle:

| Admin-extras key | Meaning |
|---|---|
| `openmdm.server_url` | MDM base URL, as reachable from the device (required for self-enrollment) |
| `openmdm.device_secret` | enrollment secret for the HMAC path (optional with pinned-key enrollment) |
| `openmdm.enrollment_token` | enrollment token / device code (optional) |
| `openmdm.policy_id`, `openmdm.group_id` | initial assignment (optional) |

Generate the QR with the OpenMDM CLI (≥ 0.6.0):

```bash
npx @openmdm/cli enroll qr \
  --server-url https://mdm.example.com/mdm \
  --apk-url https://github.com/azoila/openmdm-android/releases/download/<tag>/openmdm-agent-<tag>.apk \
  --checksum <from the release's provisioning-checksum.txt> \
  --output enrollment.png
```

After scanning, the platform downloads and verifies the APK, sets it as
Device Owner, and the agent self-enrolls on first connectivity:

```bash
adb logcat -s ProvisioningMode PolicyCompliance ProvisioningHandoff MDMDeviceAdmin EnrollmentWorker
```

`PolicyCompliance` reports `server=<url>` or `server=not supplied`, which is the
quickest way to tell "the QR never carried a server URL" apart from "it did, and
enrollment failed later".

If you built your own APK, compute its checksum with `apksigner` — the APK
is signed with APK Signature Scheme v2+, which `keytool -printcert -jarfile`
cannot read:

```bash
BT="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
"$BT/apksigner" verify --print-certs agent-release.apk \
  | awk '/certificate SHA-256 digest/ {print $NF; exit}' \
  | xxd -r -p | base64 | tr '+/' '-_' | tr -d '='
```

## Zero-touch enrollment

Configure your devices through [Android Zero-Touch](https://www.android.com/enterprise/management/zero-touch/) or Samsung Knox, using the same DPC component and admin-extras bundle as the QR payload.

Like QR, this path installs the DPC through the platform, so it requires an
approved DPC — see
[Play Protect and the DPC allowlist](#play-protect-and-the-dpc-allowlist).
