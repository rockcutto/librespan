# Inbound XML layer: invariants, harnesses and what each one proves

The code under test is `eu.siacs.conversations.xmpp.xml.security` (`StrictXmlTokenReader`,
`BoundedXmlInputReader`, `XmppXmlBudget`, `XmppXmlLimits`, `XmlNames`) as wired into
`XmlReader` / `TagWriter` / `XmppConnection`. `Config.XMPP_XML_SECURITY_LAYER` is `false`.

## Harness

`fuzzing/harness/kotlin` is one source tree compiled twice:

| Where | Parser | Purpose |
|---|---|---|
| `fuzzing` module (`CorpusReplay`, Jazzer targets) | standalone kxml2 2.3.0 | coverage-guided fuzzing, deterministic replay |
| app JVM unit tests (`ChunkedInvariantsTest`, Robolectric) | Android platform parser (`com.android.org.kxml2`) | the parser production uses |

* `Fragmentation.kt` - `ChunkPlan` (cyclic read sizes), `FragmentingInputStream` (bytes before UTF-8
  decoding), `FragmentingReader` (UTF-16 code units). A plan is data, so every run is reproducible.
* `Outcome.kt` - `ParseOutcome`: `Accepted(events)` or `Rejected(events, condition)`. A protocol
  rejection is a value; any other throwable propagates, and `InvariantViolation` (an `AssertionError`)
  is never caught by the harness. `drive()` also asserts that a rejection is fatal.
* `Oracle.kt` - `Checker.checkInput` (invariants below). `Profile` selects limits and oracle strength.
* `Serializer.kt` - canonical XML for a token list (round trip, stanza isolation).
* `StructuredCases.kt` - scenarios with a fixed expected outcome (boundaries, truncation, names...).
* `MutationSmoke.kt` - small deterministic mutation run that validates the oracle itself.
* `ChunkedInput.kt` - fuzzer layout `[n][n plan bytes][xml]`; a reproducer fixes document and plan.

Profiles: `normal` (production limits), `counting` (tiny counters, production byte ceilings) and
`tiny` (everything tiny). Token, frame and stream-level token ceilings are charged per parser read,
so near them the outcome may move by one read-ahead chunk (<= 8192 chars). `normal` and `counting`
cannot reach them with inputs <= 32 KiB, so their oracle is exact; in `tiny` the only tolerated
disagreement between fragmentations is accept versus `resource-constraint`.

## Invariants

| # | Invariant | Checked by | Boundary |
|---|---|---|---|
| I1 | same document + plan => same outcome | `Checker` | kxml2 and Android |
| I2 | a rejection is fatal: later `readTag()` rethrows the same condition, never returns a tag or end | `drive`, `StrictXmlTokenReaderTest`, `XmlReaderStreamModeTest` | XML layer; `XmlReader` wrapper |
| I3 | delivered tokens nest, stay inside depth/element/attribute/token/logical limits (recounted from the tokens alone) and hold only XML 1.0 characters | `checkShape` | XML layer |
| I4 | non-UTF-8 bytes are never accepted; valid UTF-8 is `unsupported-encoding` only when the document opens with a declaration naming another encoding | `Checker`, structured cases | XML layer (byte level) |
| I5 | accepted by one fragmentation => accepted by all with identical tokens; delivered tokens of all runs are prefixes of each other; conditions of rejections may differ | `Checker.compare` | XML layer |
| I5b | the parser's own read-ahead (internal buffer size) is one more fragmentation: outcome class and accepted tokens do not depend on it | `Checker.checkAgainst`, `CorpusReplay` (buffers 8192/128/16), `ChunkedInvariantsTest` (Android buffer 16/128/1024/8192) | XML layer |
| I6 | a reader reused after any outcome parses a fixed document like a fresh reader | `checkReset`, structured cases | XML layer (`setInput` restart) |
| I7 | accepted tokens re-serialized and parsed again are identical (Unicode, entities, namespaces) | `checkCanonical` | exact profiles |
| I8 | each delivered stanza parses alone with identical tokens; reordering stanzas changes nothing | `checkCanonical` | exact profiles |
| I9 | every counting limit and the markup ceiling are exact at limit-1 / limit / limit+1 for every fragmentation | structured `boundary/*`, `markup-ceiling/*` | exact profiles |
| I11 | the XML declaration, if any, is `version='1.0'` and (if it names one) `encoding` UTF-8; other versions are `not-well-formed`, other encodings `unsupported-encoding`; it is only recognised at the very start of each stream | `BoundedXmlInputReader`, structured `declaration-*`, `BoundedXmlInputReaderTest` | XML layer |
| I10 | a truncated stanza is never delivered; EOF between stanzas is a normal end | structured `truncation` | XML layer |

## Not covered by the harness (needs Android or network tests)

* Behaviour of `XmppConnection` with the flag enabled over a real socket: the flag is a compile-time
  constant, so only the pieces are tested (`XmppReconnectLifecycleTest`: rejection -> `STREAM_ERROR`,
  transport closed, no downgrade, stale attempt ignored, invalid stanza never assigned, new reader per
  attempt).
* The terminal `<stream:error>` write path (`TerminalXmlWriteGate`, `TagWriter`) - unit tests only.
* Numeric character references above U+FFFF: kxml2 2.3.0 truncates them to one char, so the kxml2
  harness avoids them and `ChunkedInvariantsTest.supplementaryCharacterReferences...` checks the
  Android parser.
* EOF in the middle of a stanza: Android reports `not-well-formed`, kxml2 ends silently. Both deliver
  nothing (I10); the different signal is not an invariant.
* Memory use and timing on a device.

## Commands

Deterministic (not fuzzing): `sh ./gradlew -p fuzzing replayCorpus [-Pmutations=N]` (public fixtures only; see below).
Android parser: `sh ./gradlew :testConversationsFreeDebugUnitTest --tests '*ChunkedInvariantsTest*'`.

### Byte-level fuzzing

Pass `-dict=fuzzing/dict/xmpp-xml.dict` to the byte-level targets. Entries are at most 64 bytes
(the libFuzzer word limit). The dictionary contains stream and stanza fragments, restricted
constructs, references, XML name violations, namespace URIs and UTF-8 edge sequences.
The structured `long-names` case exercises longer names.

## Generative XMPP acceptance

`InboundXmlAcceptanceFuzzTarget` uses `FuzzedDataProvider` to choose productions from `StanzaGrammar`.
The grammar emits bounded UTF-8 streams with expected tokens and routes. It covers SM, Carbons,
Message Processing Hints, MUC history and occupant presence, subscriptions, legacy version
and time IQs, IQ errors, legacy OMEMO XML, XEP-0359 IDs and an IQ carried as a forwarded payload.
The normal profile requires acceptance, the expected tokens and stanza boundaries, and the
existing fragmentation, round-trip and isolation checks. These checks perform several parses
per generated stream. The 256-contact roster is a separate deterministic case.

**No declaration accepted.** An otherwise valid UTF-8 stream must be accepted with or without
an XML declaration. RFC 6120 §11.5 recommends sending the declaration. The explicit
`valid-xmpp/no-declaration` case runs on Android and standalone kxml2. The generator
also varies declaration presence.

The target checks the route selection used by `XmppConnection.processStream` up to handler
selection. The hooks are active during reader construction, input setup, token reads
(including reparses) and route selection. The oracle constructs inputs, serializes and compares
tokens outside the hook scope. A guarded socket, file, process, JNDI or StAX call is reported as
`FuzzerSecurityIssueHigh`. The StAX hook detects entry to the API.

Run a short smoke with Jazzer 0.30.0 on PATH from the repository root. Keep the working directory
outside the repository so any findings stay outside the public fixture directories.

```sh
sh ./gradlew :compileConversationsFreeDebugJavaWithJavac
sh ./gradlew -p fuzzing writeFuzzClasspath acceptanceHooksJar
classpath="$(cat fuzzing/build/fuzz-classpath.txt)"
hooks="$PWD/fuzzing/build/libs/acceptance-hooks.jar"
accept_dir="$(mktemp -d /tmp/librespan-accept.XXXXXX)"
pkg=eu.siacs.conversations.xmpp.xml.security.fuzz
(
    cd "$accept_dir" || exit 1
    jazzer --cp="$hooks:$classpath" \
        --target_class="$pkg.InboundXmlAcceptanceFuzzTarget" \
        --custom_hooks="$pkg.AcceptSideEffectHooks" \
        -runs=100 -verbosity=1 -seed=6120
)
```

For a one-hour acceptance run, use the variables from the smoke setup.

```sh
(
    cd "$accept_dir" || exit 1
    jazzer --cp="$hooks:$classpath" \
        --target_class="$pkg.InboundXmlAcceptanceFuzzTarget" \
        --custom_hooks="$pkg.AcceptSideEffectHooks" \
        -max_total_time=3600 -artifact_prefix="$accept_dir/" -rss_limit_mb=1024
)
```

## Generative mixed XMPP streams

`InboundXmlMixedStreamFuzzTarget` wraps an otherwise valid message containing one XML comment or
processing instruction with 0–4 valid prefix stanzas and 1–4 valid suffix stanzas. For whole input
and each byte and character fragmentation, the checker requires the exact token prefix followed
by a latched `restricted-xml` error. The incomplete message may contribute raw tokens. The
completed stanzas must equal the valid prefix exactly. After each rejection the same reader
must accept the reset document with the same tokens as a fresh reader.

The mixed message body contains text on both sides of `&amp;` and a supplementary character.
`StrictXmlTokenReader.readText` coalesces consecutive text and entity tokens before publishing a
`TEXT` event. A comment or PI before `</body>` makes `nextChecked` throw while the text is still
buffered, so the token prefix stops at `<body>`. A comment or PI after `</body>` makes the prefix
include one coalesced `TEXT` event and the body end tag.

The target covers the XML reader's delivery boundary. Shared structured cases exercise both
forbidden constructs at each injection position on standalone kxml2 and the Android parser
with whole input and every `ChunkPlan.STANDARD` plan for both byte and character feeds.
To fuzz, use the acceptance setup above with
`--target_class="$pkg.InboundXmlMixedStreamFuzzTarget"` and a separate work directory outside
the repository. The same `AcceptSideEffectHooks` apply during production calls.

## XML declaration validation

XML declaration: neither supported parser receives the declared encoding (they are handed decoded chars)
and both ignore the declared version, so `BoundedXmlInputReader` validates the declaration itself. XML 1.1
is refused rather than supported; as far as I know its Name productions equal XML 1.0 fifth edition, so the
difference that matters is character handling (control characters, NEL/LINE SEPARATOR normalization), which
the parsers do not implement either.

## Decision: pin the kxml2 read buffer (`FixedBufferKXmlParser`)

**Problem.** kxml2 2.3.0 sizes its read buffer in the constructor as
`freeMemory() >= 1 MiB ? 8192 : 128`. On a tight heap two parses of the same bytes read the input in
different steps, so a malformed document is rejected at a different point (restricted-xml after 4 tokens
versus unsupported-encoding after 0). The determinism check I1 then fails and the finding does not
reproduce on a quiet heap (Jazzer finding 33eac80e9bad1124, seed
the private reproducer `regression_finding_002_parser_buffer_size`; its public form is `ReadAheadCase`). Runs made before this change used the
unpinned parser, so their coverage depended on heap state and should be repeated.

**Why 8192.** It is the buffer of the parser production uses. Verified from AOSP source and by
measurement:

* AOSP `libcore` `KXmlParser.java` at `android-7.0.0_r1` (API 24, the app's minSdk) and
  `android-14.0.0_r1` (API 34) are identical except for the package line: line 142
  `private char[] buffer = new char[8192];` (an initializer, not memory dependent), and the only read
  from the input is line 1516 `reader.read(buffer, limit, buffer.length - limit)`.
* `buffer` is reassigned only when a content source is pushed or popped (replacement text of declared
  entities, lines ~2152-2173). DOCTYPE and entity declarations are rejected by this layer, so that path
  is not reachable.
* Robolectric (SDK 34) shows `char[8192]` on the live parser.

Note: the size of an individual read request is the free tail `8192 - limit`, not a constant 8192, so
real read sizes vary between 1 and 8192. That variation is covered by the fragmentation plans and I5b,
not by the buffer size itself. Versions between API 24 and 34 were not individually checked.

**Why not 128.** 128 is only kxml2's low-memory fallback. Production never reads in 128-char steps, so
using it as the default would spend the campaign on a read pattern that does not exist on a device and
misalign the plans built around 8191/8192/8193 and the 8160+ seed sizes.

**What compensates for fixing one size (I5b).** Other sizes are checked on purpose, as one more
fragmentation, with the same accept/reject relation as I5: `CorpusReplay` runs every file, structured
case and mutation seed with kxml2 buffers 8192, 128 and 16 and compares 8192 against 128 and 16
(`Checker.checkAgainst`); `ChunkedInvariantsTest` does the same on the Android parser with its `buffer`
field replaced by 16, 128, 1024 and 8192.

**Failure mode.** The class fails loudly: a missing `srcBuf` field throws `IllegalStateException`
(seen as `ExceptionInInitializerError`, then `NoClassDefFoundError`, and `replayCorpus` exits 1), and the
constructor checks the buffer length after writing it. It never falls back to an ordinary parser.
All fuzz targets (`InboundXmlFuzzTarget`, `InboundXmlTinyLimitsFuzzTarget` through `driveStrictReader`,
the three chunked targets and `CorpusReplay`) construct only `FixedBufferKXmlParser`.

**Remaining risk.** Both the kxml2 `srcBuf` and the Android `buffer` are private fields reached by
reflection. A parser update that renames them breaks the fuzz build loudly. On the Android side the two
tests that need the field (`invariantsHoldWithVariedAndroidBufferSizes`,
`readAheadMovesTheRejectionPointButNeverTheOutcomeClass`) **fail**, not skip, when `buffer` is missing,
is not a `char[]`, or no longer starts at `PLATFORM_PARSER_BUFFER_CHARS` (8192); the failure message says
to re-check AOSP `KXmlParser` and this file. `invariantsHoldWithDefaultAndroidBuffer`, the structured
cases and the mutation run use no reflection, so the Android parser is checked even when the hook breaks.
The harness `FragmentingInputStream.available()` is pinned to 0 (`FragmentationTest`), because
`StreamDecoder` reads ahead when it is not.

## Public and private tests

**Public** (what CI runs, reproducible from a clean checkout): the standard test suite under `src/test`, excluding `PrivateSecurityRegressionTest`, the shared
harness, and the fixtures listed in `fuzzing/corpus/PUBLIC_FIXTURES.sha256` (`corpus/xml`,
`corpus/chunked`, 31 files at the time of writing). The manifest is exact: `PublicFixtureManifestTest`,
`FuzzCorpusReplayTest`, `ChunkedInvariantsTest` and `replayCorpus` fail if a file is missing, differs, or
is present but not listed, so a private reproducer dropped into the public corpus is a red build, not a
test that passes on one machine only. To change the set, change the files and the manifest together
(`cd fuzzing/corpus && sha256sum -c PUBLIC_FIXTURES.sha256` checks it). Public failures print full
diagnostics; nothing in the public tests redacts output, because nothing private is read.

**Private** (reproducers of security findings, never committed): a directory outside the repository,
for example `~/fuzz-results/librespan-xml/private-regressions`, with

    xml/       raw documents (Jazzer artifacts of the Normal and Tiny targets)
    chunked/   [plan length][plan bytes][xml] files (artifacts of the chunked targets)

Replay it on the standalone parser and on the Android parser:

    export LIBRESPAN_PRIVATE_SECURITY_CORPUS=~/fuzz-results/librespan-xml/private-regressions
    sh ./gradlew -p fuzzing replayPrivate
    sh ./gradlew :testConversationsFreeDebugUnitTest -PprivateSecurityTests

Both fail, they never skip, when the variable is unset, the directory is missing, empty, laid out wrongly
or inside the repository. `PrivateSecurityRegressionTest` is excluded from every normal run by
build.gradle and is the only class run with `-PprivateSecurityTests` (the task is never up to date,
because the corpus is read from the environment). Save new Jazzer artifacts there, not under `fuzzing/`;
the `.gitignore` entries for `findings-*`, `corpus-run-*` and `Crash_*.java` are only a safety net.

**No silent skips.** Gradle reports `@Ignore` and `Assume` as success, so CI runs
`.github/scripts/verify-security-test-reports.py` after the JVM tests: every test class in
`eu.siacs.conversations.xmpp.xml.security` and `eu.siacs.conversations.xml`, plus
`XmppReconnectLifecycleTest`, must have run, with no failure and no skipped test; a fixed list of key
classes must be present; the private suite must not appear in a public run.
Reports for both Debug and Release are mandatory.
This check does not guarantee detection of every deleted test method.

**Public equivalents of private reproducers.** `ReadAheadCase` (the read-ahead property of Jazzer finding
33eac80e9bad1124) and the structured cases `xmlns-element-rejected/*` and `xml-namespace-roundtrip/*`
cover the defect classes of the private reproducers. They are not the same inputs; full equivalence of their regression coverage has not been established.

## Security disclosure policy

LibreSpan maintains an open security architecture and follows
responsible vulnerability disclosure.

- Security architecture, invariants, general regression tests
  and fuzzing infrastructure are public.
- Newly discovered vulnerabilities and original reproducer inputs
  remain private until remediation and disclosure review.
- Public regression fixtures require review before publication.
- Public CI retains standard diagnostics and failure reporting.
- CodeQL and other security checks remain enabled.
- Private testing must not weaken public test coverage.
