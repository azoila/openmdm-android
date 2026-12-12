# OpenMDM Android

[![Maven Central](https://img.shields.io/maven-central/v/br.com.zoila.openmdm/openmdm-agent)](https://central.sonatype.com/namespace/br.com.zoila.openmdm)
[![CI](https://github.com/azoila/openmdm-android/actions/workflows/ci.yml/badge.svg)](https://github.com/azoila/openmdm-android/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

The device side of [OpenMDM](https://github.com/azoila/openmdm): an Android
device agent you ship as your own app, and the library it is built on.

The agent enrolls a device with an OpenMDM server, then keeps it managed. It
applies policy, runs remote commands, installs and updates apps silently as
Device Owner, runs a kiosk launcher with a local unlock, pins the server's TLS
certificate, and updates itself.

> [!NOTE]
> **0.x: APIs may change between releases.** QR, NFC and zero-touch
> provisioning depend on Google's DPC allowlist, which OpenMDM is not on;
> evaluate with ADB. See [Provisioning](docs/provisioning.md).

## Modules

| Artifact | Module | What it is |
|---|---|---|
| `br.com.zoila.openmdm:openmdm-agent` | `:agent-core` | The agent as a library: service, enrollment, commands, kiosk launcher, local unlock, pinning, self-update, provisioning. |
| `br.com.zoila.openmdm:openmdm-android` | `:library` | Building blocks: `MDMClient`, `DeviceManager`, kiosk and policy managers, enrollment identity, certificate pinning. |
| — | `:agent` | Demo app: `:agent-core` configured from Gradle properties. Each GitHub release attaches a signed APK. |

Requires Android 7.0 (API 24) or newer.

## Install

```kotlin
// build.gradle.kts of your app
dependencies {
    implementation("br.com.zoila.openmdm:openmdm-agent:0.6.1")
}
```

The agent uses Hilt. Apply the Hilt and KSP plugins in your app, plus the
`google-services` plugin with your own Firebase project if you want
push-delivered commands.

## Ship your own agent

Subclass `OpenMdmAgentApplication` and return your deployment's configuration:

```kotlin
@HiltAndroidApp
class FleetAgentApp : OpenMdmAgentApplication() {
    override fun agentConfig() = AgentConfig(
        serverUrl = "https://mdm.example.com/mdm",
        serverHost = "mdm.example.com",
        serverPins = ServerCertificatePinner.AMAZON_TRUST_ANCHOR_PINS.toList(),
        kioskAppPackages = listOf("com.example.kiosk"),
    )
}
```

```xml
<!-- AndroidManifest.xml: the agent's components merge in from the library -->
<application
    android:name=".FleetAgentApp"
    android:icon="@mipmap/ic_launcher"
    android:label="@string/app_name"
    android:theme="@style/Theme.OpenMDMAgent">

    <!-- The agent configures WorkManager itself; release lint requires
         the default initializer to be removed in the app's manifest. -->
    <provider
        android:name="androidx.startup.InitializationProvider"
        android:authorities="${applicationId}.androidx-startup"
        android:exported="false"
        tools:node="merge">
        <meta-data
            android:name="androidx.work.WorkManagerInitializer"
            android:value="androidx.startup"
            tools:node="remove" />
    </provider>
</application>
```

| `AgentConfig` | Meaning |
|---|---|
| `serverUrl` | Default server. A URL from managed provisioning takes precedence. |
| `deviceSecret` | Shared secret for HMAC enrollment, the fallback when the server cannot do device-key enrollment. A secret from provisioning takes precedence. |
| `serverHost`, `serverPins` | TLS pinning; off when either is empty. Pin trust anchors (roots), never a leaf. |
| `pinOverridePublicKey` | Base64 P-256 key that verifies signed pinning-override orders, to recover from a certificate change. |
| `kioskAppPackages` | The app the device exists to run. The launcher waits for it and opens it, and unenroll removes it. |
| `deviceCodeInMethod` | Send manual enrollments as `device_code:<code>`, for servers that look devices up by pairing code. |
| `httpLogging` | Log HTTP bodies. Development only. |
| `signals` | Listen for MQTT signals when the server grants a ticket (default on). Servers without the ticket route, or with the channel off, grant none. |
| `signalBrokerPins` | TLS pins per broker host. The server's pins are never applied to the broker. Pin roots; AWS IoT ATS endpoints chain to `AMAZON_TRUST_ANCHOR_PINS`. |
| `signalKeepAliveSeconds` | MQTT keepalive (default 240). Each ping costs data on cellular. |

### MQTT signals

With an OpenMDM server that has a signal channel, the agent keeps a
subscribe-only MQTT-over-WebSocket connection to its own topic
(`{prefix}/devices/{deviceId}/signals`) and syncs on every message.

- **Connecting:** each attempt fetches a fresh ticket from `GET /agent/signals/ticket`. The ticket is the MQTT password, and the agent connects with the client ID the server grants (stable per device, so the broker drops a stale session when the device reconnects; servers before `@openmdm/core` 0.14 grant none and a random ID is used). The agent opens the ticket's URL as given, so an AWS IoT authorizer name stays in its query (AWS IoT refuses the upgrade if the name is also sent as a header).
- **Reconnecting:** when the connection drops, the agent backs off from 5 to 60 seconds with jitter. It syncs once on every new subscription, to catch anything signalled while it was away.
- **Restarts:** if Android kills and restarts the agent's service, the heartbeat and the signal channel start again with it. Timeouts use a monotonic clock, so a device whose date is corrected while connected keeps its keepalive.
- **Network changes:** when the default network changes (Wi-Fi to cellular, a new cellular attach, new addresses), the agent reconnects after about a second, at most once every 10 seconds. It doesn't wait for the keepalive to notice the dead socket.
- **Turning off:** a `null` ticket, or a server without the route, stops the channel until the agent restarts or the device re-enrolls.
- **What it doesn't replace:** FCM, the heartbeat and polling are unchanged. A signal only makes a sync happen sooner, and the pinning-override order still arrives by FCM.

To rebrand, override the library's resources in your app: `app_name` and the
other strings (English and pt-BR are included), `Theme.OpenMDMAgent`, colors
and the launcher icon.

Other apps on the device reach the agent through the content provider
`com.openmdm.agent.provider`. The authority is fixed, so a device runs one
agent.

The [`:agent`](agent) module is a complete example. It reads the configuration
from Gradle properties (`-PmdmServerUrl`, `-PmdmServerPins`,
`-PmdmKioskAppPackages`, …) and refuses to build an unpinned release unless
you pass `-PallowUnpinnedRelease=true`.

## Use the library directly

To add MDM to an existing app without the agent:

```kotlin
implementation("br.com.zoila.openmdm:openmdm-android:0.6.1")
```

```kotlin
val client = MDMClient.Builder()
    .serverUrl("https://mdm.example.com/mdm")
    .deviceSecret(secret)
    .onTokenRefresh { token, refreshToken -> store.save(token, refreshToken) }
    .build()

val device = DeviceManager.create(context, MyDeviceAdminReceiver::class.java)
if (device.isDeviceOwner()) {
    device.installApkSilently(apkUrl, "com.example.app", expectedSha256 = sha256, requireHash = true)
    device.startLockTaskMode("com.example.app")
}
```

Every request carries `X-Openmdm-Protocol: 2`, which needs OpenMDM server
0.3.0 or newer. See [Compatibility](docs/compatibility.md) for the server, CLI
and hardware matrix.

## Try it

Each [release](https://github.com/azoila/openmdm-android/releases) attaches a
signed demo agent APK and the checksum that QR provisioning needs. For a
guided walkthrough against a local server, see the
[openmdm-demo Android quick start](https://github.com/azoila/openmdm-demo/blob/main/docs/android-quickstart.md).

```bash
adb install openmdm-agent-<tag>.apk
adb shell dpm set-device-owner com.openmdm.agent/.receiver.MDMDeviceAdminReceiver
```

[Provisioning](docs/provisioning.md) covers ADB, QR, zero-touch and Play
Protect's DPC allowlist.

## Build from source

```bash
./gradlew :library:testDebugUnitTest :agent-core:testDebugUnitTest
./gradlew :agent:assembleDebug
./gradlew publishToMavenLocal
```

## Releasing

Set `VERSION_NAME` in `gradle.properties`, commit, and push a tag
`v<version>`. The Publish workflow runs the tests and publishes both artifacts
to Maven Central. Publishing the GitHub release for the tag attaches the demo
APK. Published versions are final: a fix ships as a new version.

Releases up to 0.4.0 were published through JitPack as
`com.github.azoila.openmdm-android:library`. They stay there; new releases go
only to Maven Central.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Report vulnerabilities privately as
described in [SECURITY.md](SECURITY.md).

## License

[MIT](LICENSE)
