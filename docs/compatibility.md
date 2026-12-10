# Compatibility

## Version matrix

This Android agent speaks protocol **v2** (the `X-Openmdm-Protocol: 2` header).
These are the pieces that have to agree, as recorded for agent **v0.4.0**
(not yet re-checked for 0.5.0):

| Component | Minimum | Latest published | Why the minimum |
|---|---|---|---|
| [OpenMDM Server](https://github.com/azoila/openmdm) (`@openmdm/core`) | 0.3.0 | 0.11.1 | Protocol v2 floor. |
| ↳ for device-pinned-key enrollment | 0.9.0 | 0.11.1 | `GET /agent/enroll/challenge` must exist, and the database adapter must implement challenge storage — the bundled Drizzle adapter does. Older servers answer 503 and the agent falls back to HMAC on its own. |
| [`@openmdm/cli`](https://www.npmjs.com/package/@openmdm/cli) | 0.6.0 | 0.6.2 | The `enroll qr` subcommand. |
| [`openmdm-demo`](https://github.com/azoila/openmdm-demo) | — | unversioned | Ships no releases or tags; track `main`, which pins its own server package versions. |
| Android | 7.0 (API 24) | — | `minSdk 24`; the demo agent targets API 35. QR and zero-touch provisioning need the API 31+ handshake, which the agent implements. |

Latest-published figures are as of 2026-09-02; running the newest release of
each is recommended. The API protocol itself is defined in the `@openmdm/client`
TypeScript package — keep the Kotlin models in sync when updating it.

Two things the matrix cannot express, both of which will stop an enrollment
that is otherwise version-correct:

- **The QR must carry a server URL.** Without `openmdm.server_url` in the
  admin-extras bundle the device becomes Device Owner and has nothing to enroll
  against. See [QR Code Provisioning](provisioning.md#qr-code-provisioning).
- **Without an `openmdm.enrollment_token`, the server must be configured to
  auto-enroll** (`autoEnroll: true`, the demo default). The agent sends an empty
  token, and a server that requires one will reject it.

## Verified hardware

Device Owner behaviour varies by OEM and Android version, so this table records
what has actually been *run*, not what ought to work.

| Device | Android | DPC | QR → Device Owner | Server enrollment | Policy applied | Source |
|---|---|---|---|---|---|---|
| Samsung SM-X210 | 16 | OpenMDM v0.4.0 | ❌ blocked by Play Protect (accepted once, blocked on later attempts) | ❌ | ❌ | community report |
| Samsung SM-X210 | 16 | *control:* Google TestDPC 9.0.12 | ✅ | n/a | n/a | same reporter, same host and network |

The TestDPC row is a control, not an OpenMDM result. It is what makes the row
above it readable: the hardware, the setup wizard, the QR flow, the hosting and
the network are all fine, and what fails is the DPC identity — see
[Play Protect and the DPC allowlist](provisioning.md#play-protect-and-the-dpc-allowlist).

No maintainer-run end-to-end verification on physical hardware is recorded yet —
this is exactly the gap the development-status note in the README refers to. The community report above also predates the fix in which enrollment
is queued from the policy-compliance activity rather than from the
`PROFILE_PROVISIONING_COMPLETE` broadcast alone; note that its enrollment column
was never reached, because provisioning was blocked before the agent ran.

If you complete a run — or fail one — please open an issue with the device model,
Android version, agent version, and the logcat output from the tags listed under
[QR Code Provisioning](provisioning.md#qr-code-provisioning). Failed runs are as useful as
successful ones here, and both get added to this table.
