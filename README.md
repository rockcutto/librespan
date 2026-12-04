# LibreSpan

**LibreSpan** is an open-source Android XMPP messenger focused on
privacy, usability and provider independence.

Derived from **Conversations** through **AnotherIM**, LibreSpan
introduces its own local data protection and storage architecture
alongside a redesigned user interface.

LibreSpan does not require a specific XMPP server, registration
provider or project-operated service.

## Highlights

- Provider-independent XMPP with OMEMO
- Secure Content Store (SCS)
- Protected local search
- App Lock and High Security
- Simplified and responsive user interface
- UnifiedPush and self-hosted push infrastructure

## Screenshots

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/01_chats.png" width="260" alt="LibreSpan chat list">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02_chat.png" width="260" alt="LibreSpan conversation">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/03_privacy_and_protection.jpg" width="260" alt="LibreSpan privacy and protection settings">
</p>

## Downloads

- [F-Droid](https://f-droid.org/packages/com.librespan/)
- [GitHub Releases](https://github.com/rockcutto/librespan/releases)

## Security

LibreSpan extends the XMPP and OMEMO security model with its own
local data protection architecture.

The Secure Content Store provides controlled access to protected
message content and media. App Lock and High Security provide
separate layers of local access and cryptographic key protection.

See the [Security Policy](SECURITY.md) for the security model,
data protection boundaries, recovery behavior and vulnerability
reporting guidance.

## Infrastructure

LibreSpan works with existing XMPP services or self-hosted
communication infrastructure.

LibreSpan does not require project-operated servers or services.

## Build

LibreSpan supports ABI-specific Android builds for:

- `armeabi-v7a`
- `arm64-v8a`
- `x86`
- `x86_64`

```bash
./gradlew assembleLibreSpanDebug
./gradlew assembleLibreSpanRelease
```

Build outputs:

```text
build/outputs/apk/conversationsFree/
```

The internal Android variant remains `ConversationsFree`.
The LibreSpan Gradle aliases are the supported build commands.

Each ABI-specific APK receives its own version code derived from
the base application version code.

Signed APKs are published through GitHub Releases.
F-Droid builds the application from the corresponding tagged
source revision.

## Translations

Help make LibreSpan available in more languages.

Translations are managed using
[Weblate](https://hosted.weblate.org/projects/librespan/).

[![Translation status](https://hosted.weblate.org/widget/librespan/svg-badge.svg)](https://hosted.weblate.org/projects/librespan/)

Translation contributions are welcome!

## Upstream and provenance

LibreSpan is derived from Conversations through the Narayana fork
line, including Conversations Classic and AnotherIM.

[Daniel Gultsch (iNPUTmice)](https://codeberg.org/iNPUTmice)
is the original developer and principal upstream maintainer
of Conversations.

Historical AnotherIM/Narayana identifiers may remain in the
source code as provenance traces, not current branding.

Detailed source lineage, attribution and file-level licensing
are documented in
[Provenance and Licensing](docs/legal/PROVENANCE_AND_LICENSING.md).

## Support LibreSpan

LibreSpan is an independent open-source project.

If you find LibreSpan useful and would like to support its development,
you can send a donation in Monero (XMR):

```text
83uevENGJ7fKExiAgV8BeB4fzEGDgNmcm989GGaSaFzUcMUrUuYxhSzPmrhMwjXiqSQqBcWkWzz8cH3C1bN58enABYzeXBJ
```

Support is entirely optional.

## License

The LibreSpan Android application is distributed under the
**GNU General Public License v3**.

See [LICENSE](LICENSE).

Upstream copyright notices and GPL obligations must be preserved.
Release attribution and bundled third-party/data notices are
summarized in [NOTICE](NOTICE).

Some independently authored LibreSpan security/storage files carry
their own `SPDX-License-Identifier: MPL-2.0` and provenance markers
such as `NATIVE-CORE` or `NATIVE-ANDROID`.

These file-level licenses do not relicense inherited GPL code
or remove the GPL obligations that apply to distribution of
the application as a whole.

See [Provenance and Licensing](docs/legal/PROVENANCE_AND_LICENSING.md)
for the current audit status.
