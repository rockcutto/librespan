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

Deterministic (not fuzzing): `sh ./gradlew -p fuzzing replayCorpus [-Pmutations=N]`.
Android parser: `sh ./gradlew :testConversationsFreeDebugUnitTest --tests '*ChunkedInvariantsTest*'`.

Dictionary: `fuzzing/dict/xmpp-xml.dict` (every entry is at most 64 bytes, the libFuzzer word limit; a longer
name is covered by the structured `long-names` case, not the dictionary) (pass as `-dict=fuzzing/dict/xmpp-xml.dict`). It holds stream and
stanza fragments, restricted constructs, entity and character references (including surrogates,
U+FFFE and out-of-range values), XML Names violations, namespace URIs, and UTF-8 edge sequences.

XML declaration: neither supported parser receives the declared encoding (they are handed decoded chars)
and both ignore the declared version, so `BoundedXmlInputReader` validates the declaration itself. XML 1.1
is refused rather than supported; as far as I know its Name productions equal XML 1.0 fifth edition, so the
difference that matters is character handling (control characters, NEL/LINE SEPARATOR normalization), which
the parsers do not implement either.
