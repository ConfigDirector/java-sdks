# Changelog

Changes to `com.configdirector:openfeature-server-provider`. Other artifacts
published from this repository keep changelogs of their own.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this artifact
follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.11.0] - 2026-12-30

### Added

- Configs can now have prerequisites. A config with prerequisites runs its targeting rules only for a
  context that meets every one of them: each prerequisite names another config and the values it has
  to serve that context, or must not serve it. The provider checks them locally, before any targeting
  rule. A context that fails a prerequisite resolves to the config's not-met value with the
  OpenFeature reason `DEFAULT`, as a skipped percentage rollout does, and with the not-met value's
  `variant`: its variation's name, or its value ID for an unnamed variation or a config without
  variations. A prerequisite is also not met when its config is not among the configs the provider was
  sent, or when checking it would evaluate a sixth config of a chain of prerequisites. Checking a
  prerequisite is not an evaluation of the config it names, and ConfigDirector counts no evaluation
  of it. The evaluation is in `com.configdirector:server-sdk`, which this release will require.
- ConfigDirector sends a config's prerequisites only to SDK versions that evaluate them. An earlier
  version is sent the config with no targeting rules and the not-met value as its default targeting
  rule value, so it serves every context the not-met value: upgrading is what makes the config's
  targeting rules apply to the contexts that meet its prerequisites.

### Changed

- `PROVIDER_CONFIGURATION_CHANGED` now lists in `flagsChanged` the flags that depend on a config an
  update carried: every config that has it as a prerequisite, directly or through a chain, beside the
  configs the update carried. The same holds when an update carries a segment that the targeting rules
  of a prerequisite config use, and when an update gives a prerequisite config's key to another
  config. The change is in `com.configdirector:server-sdk`, which this release will require.

## [1.10.0] - 2026-12-15

### Changed

- The provider now computes the IDs it reports to ConfigDirector for in-code default values with
  SHA-384 instead of SHA-256. ConfigDirector resolves IDs reported under either algorithm, so nothing
  changes in what you call or in the values served. The change is in `com.configdirector:server-sdk`,
  which this release will require.
- A telemetry report is now at most 10,485,760 bytes, the most ConfigDirector accepts, so a report is
  no longer refused whole for its size. A report fills up with the tracked events first, then the
  evaluations, then the captured contexts, and what does not fit is dropped at that flush and counted
  in the report's dropped counts; the provider logs one warning per report that drops entries this
  way, naming how many evaluations and captured contexts were left out. A report under the limit is
  sent exactly as before. The provider also no longer sends a captured context whose identifier or
  name has more than 256 characters or whose traits are more than 64 KB of JSON: the config is still
  evaluated with the context, and the report counts an invalid context submission with the reason,
  as ConfigDirector counted it on arrival until now. The change is in
  `com.configdirector:server-sdk`, which this release will require.
- A streaming connection or a poll that ConfigDirector rejects, meaning it answers with a 4xx status
  other than 429 such as a 401 for a server SDK key it does not accept or a 404, no longer ends the
  connection for the life of the provider. The provider now keeps retrying on a rejection schedule
  whose steps are 1, 2, 4, 8, 16 and 32 minutes, then 60 minutes every time, counted by the
  rejections in a row, and it starts over at the first step once a connection or a poll succeeds.
  Each wait is a random length between half its step and the whole step. In polling mode the next
  poll after a rejected one waits the longer of the polling interval and the rejection wait, and
  polling returns to its interval once a poll is accepted. When a retry is accepted the provider
  reports `READY`, with one `PROVIDER_READY` event, and serves the configs' values, so an application
  recovers without a restart once the cause is repaired. The change is in
  `com.configdirector:server-sdk`, which this release will require.
- The first rejection in a row is reported as before: `setProviderAndWait` throws
  `ProviderNotReadyError` without waiting for the connection timeout, OpenFeature reports the `ERROR`
  state, and an error is logged. The logged message now names the status and the next wait, for
  example 'Connection failed with status: 401. The client will try again in 45 seconds.', where it
  said the error was unrecoverable and retry attempts would be ignored. In polling mode the message
  still carries ConfigDirector's answer in parentheses. Each later rejection in a row logs one warning
  naming the next wait. The change is in `com.configdirector:server-sdk`, which this release will
  require.
- A telemetry report that ConfigDirector rejects, meaning it answers with a 4xx status other than 413
  and 429, no longer ends telemetry for the life of the provider. The provider now pauses telemetry
  for the wait of the same schedule, counted by the rejected reports in a row: it discards the
  telemetry it holds, collects and sends nothing during the pause, then collects again and reports at
  its next flush. The count starts over once a report is accepted. Evaluations and tracked events
  during a pause are not reported and are not counted as dropped. Each rejected report logs one
  warning naming the pause, for example 'A telemetry report was rejected with status 401. Telemetry
  is paused for 45 seconds.', in place of the two warnings that said telemetry had ended. A report
  rejected while the provider is closing logs the warning without a pause. While telemetry is paused,
  the error for a context with an invalid kind is logged once per kind for the pause, and again after
  it; it was logged once for the rest of the provider's life after telemetry ended. The change is in
  `com.configdirector:server-sdk`, which this release will require.

## [1.9.1] - 2026-11-07

### Fixed

- An evaluation context with neither a targeting key nor an `id` that skips a percentage rollout is
  now resolved by the targeting rules after it, as it is after a conditional rule it does not match.
  Since 1.9.0 the skipped rollout ended the evaluation and the flag resolved to the default targeting
  rule value, even when a later rule matched the context. A later rule that applies resolves with the
  reason `TARGETING_MATCH`; `DEFAULT` stays for a context resolved to the default targeting rule
  value after a skipped rollout.
- Requires version 1.11.1 of `com.configdirector:server-sdk`, which carries the fix.

## [1.9.0] - 2026-11-06

### Added

- The provider now implements OpenFeature's tracking. `client.track(eventName, context, details)`
  reports to ConfigDirector that something happened, such as a completed checkout, so ConfigDirector
  can show it on the live feed and count it for each variation of a running experiment. Before, a
  `track` call did nothing. The value of the tracking event details is sent as the event's value,
  their other attributes as its details, and the targeting key (or `id`) and `kind` of the merged
  evaluation context as the context the event happened for.
- An event counts for an experiment only when its evaluation context has the targeting key the
  experiment's flag was evaluated with. Without one, the event is still reported. The targeting key
  of a context marked `anonymous` is not sent.
- Tracked events are sent with the next telemetry batch, at most 1,000 per batch; events beyond that
  are not reported. An event whose name does not have 1 to 150 characters is not reported. Details
  with more than 20 top-level keys or larger than 1 KB as JSON, and a value that is not a finite
  number, are left out and the event is still reported. Each of these logs one warning per telemetry
  batch. `track` does nothing in offline mode. OpenFeature's client throws on a null or empty event
  name before the provider is called.

### Changed

- The `variant` in evaluation details is now the variation's name when the config has variations and
  the variation served has a name, such as `treatment`. Before, it was always the value ID. It stays
  the value ID for a config without variations and for an unnamed variation. If you send `variant` to
  an analytics tool, an experiment's evaluations now show up under the variation names.
- An evaluation context with neither a targeting key nor an `id` now skips percentage rollouts. The
  flag resolves to the default targeting rule value with the reason `DEFAULT`, and the targeting
  rules after the rollout are not tried. Before, every such context was served the rollout's first
  share wider than 0%. Give an anonymous context a stable targeting key, such as a session ID, to
  keep it in a rollout. A rule that serves a single value still applies to a context without one.
- The evaluation counts the provider sends to ConfigDirector now say which variation was served, and
  which percentage rollout and share served it, so ConfigDirector can count the contexts each
  variation of an experiment reached.
- Requires version 1.11.0 of `com.configdirector:server-sdk`, which has the `evaluate` and `track`
  methods the provider now calls.

### Fixed

- A telemetry report larger than ConfigDirector accepts no longer stops telemetry for the life of the
  provider. That report is discarded with a warning and the next one is sent. Before, one oversized
  report ended evaluation counts until the application restarted.

## [1.8.0] - 2026-10-28

### Changed

- When no config arrives within the connection timeout, initialization now fails:
  `setProviderAndWait` throws, and the provider reports the `ERROR` state until config arrives,
  then `READY`. Before, it reported `READY` while serving in-code default values, then `READY`
  again once config arrived. To start without waiting for ConfigDirector, call `setProvider`
  instead, or catch the exception.

## [1.7.0] - 2026-10-22

### Added

- Offline mode, through the SDK's `ConnectionMode.OFFLINE`: the provider never connects to
  ConfigDirector and serves the values it was given, from a JSON file or inline, sending nothing.
  `new ConfigDirectorProvider(Consumer<ClientOptions>)` builds a provider without a server SDK key,
  which only offline mode allows, and `ConfigDirectorProvider(String, Consumer<ClientOptions>)`
  accepts a null or blank key in offline mode. If the offline values cannot be loaded,
  initialization fails: `setProviderAndWait` throws OpenFeature's `GeneralError`, and the provider
  is left in the error state. Requires version 1.10.0 of `com.configdirector:server-sdk`, which
  adds offline mode.

### Changed

- `new ConfigDirectorProvider(null)` no longer compiles, because `null` now matches both
  one-argument constructors. `new ConfigDirectorProvider((String) null)` throws
  `ConfigDirectorValidationException` as before.

## [1.6.0] - 2026-10-14

### Added

- The provider reads a top-level `kind` field of the evaluation context, beside the targeting key,
  as the ConfigDirector context kind, for example
  `new ImmutableContext("42", Map.of("kind", new Value("device")))`. Leaving it out, or setting it
  to null, means `user`, and a `kind` inside `traits` stays an ordinary trait. A kind has 1 to 64
  characters, using only lowercase letters, digits, `-` and `_`. With any other kind the whole
  context is ignored: the evaluation still resolves successfully, to the value for no context and
  without an error code, and the SDK logs an error. A `kind` that is not a string is always invalid
  and is logged and reported as its OpenFeature type and text, such as `number:42`. Requires version
  1.9.0 of `com.configdirector:server-sdk`, which adds `Context.kind()`.

### Changed

- A top-level `kind` field in the evaluation context was ignored before. An application that
  already sets one now has it evaluated as the context kind, and if it is not a valid kind the whole
  context is ignored as described above.

## [1.5.1] - 2026-10-05

### Fixed

- A segment change now emits `PROVIDER_CONFIGURATION_CHANGED` with the affected flags in
  `flagsChanged`: every flag whose targeting rules use the changed segment. Before, editing a
  segment or one of its environment overrides emitted the event with an empty `flagsChanged`.
  Requires version 1.8.1 of `com.configdirector:server-sdk`, which reports those flags in
  `ConfigsUpdatedEvent.keys()`.

## [1.5.0] - 2026-10-04

### Added

- Targeting rules can now use segments: the provider evaluates segment conditions through the
  server SDK it depends on, which reads the payload's segments. ConfigDirector only sends rules
  with segment conditions to provider versions that evaluate them, so upgrading is what makes rules
  that use segments apply to this application. Requires version 1.8.0 of
  `com.configdirector:server-sdk`, which the provider's POM declares.

### Changed

- The artifact is now published as `com.configdirector:openfeature-server-provider` from
  `https://maven.configdirector.com`, instead of as
  `com.configdirector:configdirector-openfeature-server-provider` on Maven Central, where its last
  version is 1.4.0. Upgrading means adding the repository to the build and changing the artifactId;
  the README shows both.

## [1.4.0] - 2026-10-01

### Changed

- `PROVIDER_CONFIGURATION_CHANGED` now lists the flags a full update removed in `flagsChanged`,
  after the flags the update carried. Before, a removed flag was not reported as changed. Requires
  version 1.7.0 of `configdirector-server-sdk`, which adds `ConfigsUpdatedEvent.removedKeys()`.

- The polling interval defaults to 5 minutes with a minimum of 60 seconds. A `pollingInterval`
  below the minimum is now raised to the minimum with a warning when a polling client is built,
  instead of being rejected.

## [1.3.1] - 2026-09-26

### Changed

- Include app name and version in telemetry reports to power activity graphs.

## [1.3.0] - 2026-09-25

### Changed

- A boolean, integer, or float config requested as a `String` now evaluates to the default value
  with the `TYPE_MISMATCH` reason. Reading a JSON config as a `String` still returns its raw document.

## [1.2.0] - 2026-09-23

### Fixed

- Fix bug in conditional rule evaluation incorrectly evaluating multiple conditions in an OR instead of AND.

## [1.1.0] - 2026-09-21

### Changed

- The provider now identifies itself to ConfigDirector as `java-openfeature-server-provider` with
  its own version, in the `User-Agent` header and in the SDK name and version it reports, instead
  of as `java-server-sdk`.

## [1.0.0] - 2026-09-20

### Added

- `ConfigDirectorProvider`, an OpenFeature provider backed by the ConfigDirector Java server SDK.
  It resolves boolean, string, integer, long, double and object values, maps the OpenFeature
  evaluation context onto the ConfigDirector context, reports OpenFeature reasons and error codes,
  and emits `PROVIDER_READY` and `PROVIDER_CONFIGURATION_CHANGED` events.
