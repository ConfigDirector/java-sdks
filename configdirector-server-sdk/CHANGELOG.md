# Changelog

Changes to `com.configdirector:server-sdk`. Other artifacts published from this
repository keep changelogs of their own.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this artifact
follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.13.0] - 2026-12-30

### Added

- Configs can now have prerequisites. A config with prerequisites runs its targeting rules only for a
  context that meets every one of them: each prerequisite names another config and the values it has
  to serve that context, or must not serve it. The SDK checks them locally, before any targeting
  rule. A context that fails a prerequisite is served the config's not-met value: the getters,
  `evaluate`, watchers and `getAllConfigs` return it with its value ID and variation, and `evaluate`
  and `onConfigEvaluated` handlers report it with the new reason `PREREQUISITE_NOT_MET` and
  `isDefault()` false. A not-met value that cannot be read as the requested type returns the in-code
  default value with the reason any other such value gets, for example `TYPE_MISMATCH`. A
  prerequisite is also not met when its config is not among the configs the SDK was sent, or when
  checking it would evaluate a sixth config of a chain of prerequisites. A prerequisite on a
  renamed config is checked against the newest definition the SDK was sent for that config, under
  its current key or an old one.
- Checking a prerequisite is not an evaluation of the config it names: no `ConfigEvaluatedEvent` is
  emitted for that config, and ConfigDirector counts no evaluation of it. The evaluation
  ConfigDirector receives for the config that was read carries the not-met value and the reason, and
  no percentage rollout or share.
- The `EvaluationReason` enum gains `PREREQUISITE_NOT_MET`: a `switch` expression over every reason
  without a `default` needs a case for it. ConfigDirector sends a config's prerequisites only to SDK
  versions that evaluate them. An earlier version is sent the config with no targeting rules and the
  not-met value as its default targeting rule value, so it serves every context the not-met value:
  upgrading is what makes the config's targeting rules apply to the contexts that meet its
  prerequisites.

### Changed

- A change to a config now reaches the watchers of the configs that depend on it. When an update from
  the server carries a config, the watchers of every config that has it as a prerequisite, directly
  or through a chain, are called with the newly evaluated value, and `ConfigsUpdatedEvent.keys()`
  lists those configs beside the configs the update carried. The same holds when an update carries a
  segment that the targeting rules of a prerequisite config use, and when an update gives a
  prerequisite config's key to another config.

## [1.12.0] - 2026-12-15

### Changed

- The SDK now computes the IDs it reports to ConfigDirector for in-code default values with SHA-384
  instead of SHA-256. ConfigDirector resolves IDs reported under either algorithm, so nothing changes
  in what you call or in the values served.
- A telemetry report is now at most 10,485,760 bytes, the most ConfigDirector accepts, so a report is
  no longer refused whole for its size. A report fills up with the tracked events first, then the
  evaluations, then the captured contexts, and what does not fit is dropped at that flush and counted
  in the report's dropped counts; the SDK logs one warning per report that drops entries this way,
  naming how many evaluations and captured contexts were left out. A report under the limit is sent
  exactly as before. The SDK also no longer sends a captured context whose identifier or name has
  more than 256 characters or whose traits are more than 64 KB of JSON: the config is still evaluated
  with the context, and the report counts an invalid context submission with the reason, as
  ConfigDirector counted it on arrival until now.
- A streaming connection or a poll that ConfigDirector rejects, meaning it answers with a 4xx status
  other than 429 such as a 401 for a server SDK key it does not accept or a 404, no longer ends the
  connection for the life of the client. The client now keeps retrying on a rejection schedule whose
  steps are 1, 2, 4, 8, 16 and 32 minutes, then 60 minutes every time, counted by the rejections in a
  row, and it starts over at the first step once a connection or a poll succeeds. Each wait is a
  random length between half its step and the whole step. In polling mode the next poll after a
  rejected one waits the longer of the polling interval and the rejection wait, and polling returns to
  its interval once a poll is accepted. When a retry is accepted the client becomes ready and the
  `onClientReady` handlers run, so an application recovers without a restart once the cause is
  repaired.
- The first rejection in a row is reported as before: `initialize` returns at once with the client not
  ready, and an error is logged. The error message now names the status and the next wait, for
  example 'Connection failed with status: 401. The client will try again in 45 seconds.', where it
  said the error was unrecoverable and retry attempts would be ignored. In polling mode the message
  still carries ConfigDirector's answer in parentheses. Each later rejection in a row logs one warning
  naming the next wait; a rejection that follows a successful connection or poll is reported in full
  again. Calling `initialize` again tries at once, and a rejection of that attempt is reported in full
  and counts as the next rejection in a row.
- The warning logged when initialization times out while streaming now ends 'The client will continue
  to retry. Configs will return the default value until the connection succeeds.', without the clause
  about fatal errors.
- A telemetry report that ConfigDirector rejects, meaning it answers with a 4xx status other than 413
  and 429, no longer ends telemetry for the life of the client. The client now pauses telemetry for
  the wait of the same schedule, counted by the rejected reports in a row: it discards the telemetry
  it holds, collects and sends nothing during the pause, then collects again and reports at its next
  flush. The count starts over once a report is accepted. Evaluations and tracked events during a
  pause are not reported and are not counted as dropped. Each rejected report logs one warning naming
  the pause, for example 'A telemetry report was rejected with status 401. Telemetry is paused for 45
  seconds.', in place of the two warnings that said telemetry had ended. A report rejected while the
  client is closing logs the warning without a pause. While telemetry is paused, the error for a
  context with an invalid kind is logged once per kind for the pause, and again after it; it was
  logged once for the rest of the client's life after telemetry ended.

## [1.11.1] - 2026-11-07

### Fixed

- A context without an `id` that skips a percentage rollout is now served by the targeting rules
  after it, as it is after a conditional rule it does not match. Since 1.11.0 the skipped rollout
  ended the evaluation and the default targeting rule value was served, even when a later rule, such
  as one on the app version, matched the context. The getters, `evaluate`, watches and
  `getAllConfigs` serve the later rule's value with the reason `FOUND_MATCH`; the reason
  `ROLLOUT_SKIPPED_NO_IDENTIFIER` stays for a context served the default targeting rule value after
  a skipped rollout.
- A date inside the `details` of a tracked event is sent as ISO 8601 text in UTC, such as
  `2026-12-01T00:00:00Z`, at any depth, instead of the details being left out. This covers `Instant`,
  `java.util.Date`, `OffsetDateTime` and `ZonedDateTime`, and the text counts toward the 1 KB limit.
  A `LocalDate`, a `LocalDateTime` and any other type of value still leave the details out with the
  warning.

## [1.11.0] - 2026-11-06

### Added

- `ConfigDirectorClient.evaluate(configKey, defaultValue)` and `evaluate(configKey, defaultValue,
  context)` read a config as `getValue` does and return the `ConfigEvaluation`: the value, the
  reason it was served, its value ID and its variation. Like every read, they fire
  `onConfigEvaluated` and are counted in telemetry. `value()` returns an `Object` in the type of the
  in-code default value. A class of your own that implements `ConfigDirectorClient` has to add both
  methods.
- `ConfigEvaluation.variation()` and the new `Variation` record: the `id` and `name` of the variation
  that was served. It is null when the config has no variations or the in-code default value is
  returned, and an unnamed variation has a null `name`. `onConfigEvaluated` carries it too. The
  six-argument `ConfigEvaluation` constructor is kept, so existing calls compile; a record pattern
  over the six components does not.
- `ConfigState.variation()`, `ruleId()` and `shareId()` on each `getAllConfigs` entry: the variation
  served when the config has variations, and the rule and share of the percentage rollout that
  served the value. The five-argument `ConfigState` constructor is kept, so existing calls compile;
  a record pattern over the five components does not.
- The evaluation counts the SDK sends to ConfigDirector now say which variation was served, and which
  percentage rollout and share served it, so ConfigDirector can count the contexts each variation of
  an experiment reached.
- `ConfigDirectorClient.track(eventName)`, `track(eventName, context)` and `track(eventName, context,
  options)` report to ConfigDirector that something happened, such as a completed checkout, so
  ConfigDirector can show it on the live feed and count it for each variation of a running experiment.
  The new `TrackOptions`, built with `TrackOptions.builder()`, takes a `value`, a number of any kind
  such as an amount of money, a count or a duration, and `details`, a map whose values are strings,
  numbers, booleans, nested maps and collections, or null. A class of your own that implements
  `ConfigDirectorClient` has to add the three methods.
- An event counts for an experiment only when it is tracked for a context with an `id`, the one the
  experiment's config was evaluated for. Without a context, or for a context without an `id`, the
  event is still reported. The `id` of a context marked anonymous is not sent. A context with an
  invalid kind is logged as it is for an evaluation, and the event is sent without a context.
- Tracked events are sent with the next telemetry batch, at most 1,000 per batch; events beyond that
  are not reported. An event whose name does not have 1 to 150 characters is not reported. Details
  with more than 20 top-level keys, larger than 1 KB as JSON, or holding any other type of value, and
  a `value` that is not a finite number, are left out and the event is still reported. Each of these
  logs one warning per telemetry batch. `track` never throws, and does nothing for an offline client
  or after `close`. ConfigDirector stores an event without its value when the value is written in
  more than 64 characters or has a decimal exponent beyond 400, which a `BigDecimal` can reach.

### Changed

- A context without an `id` now skips percentage rollouts. The getters, `evaluate`, watches and
  `getAllConfigs` serve it the default targeting rule value, and the targeting rules after the
  rollout are not tried. `evaluate` and `onConfigEvaluated` report it with the new reason
  `EvaluationReason.ROLLOUT_SKIPPED_NO_IDENTIFIER` and `isDefault()` false. Before, every context
  without an `id` was served the rollout's first share wider than 0%. Give an anonymous context a
  stable `id`, such as a session or device ID, to keep it in a rollout. A rule that serves a single
  value still applies to a context without an `id`. A `switch` over `EvaluationReason` with no
  `default` needs a case for the new reason.

### Fixed

- A telemetry report larger than ConfigDirector accepts no longer stops telemetry for the life of the
  client. That report is discarded with a warning and the next one is sent. Before, one oversized
  report ended evaluation counts until the application restarted.

## [1.10.0] - 2026-10-22

### Added

- Offline mode. `ConnectionMode.OFFLINE` runs a client that never connects to ConfigDirector and
  sends nothing, for example in UI tests that pin every flag to a known value. It serves the values
  in a JSON file, given with `ConnectionOptions.Builder.file(Path)`, or given inline with
  `values(Map<String, ?>)`; `ConnectionOptions.file()` and `values()` return them. Each value takes
  its config type from the value itself: a boolean, a whole number (`Integer` or `Long` inline), any
  other number (`Float` or `Double` inline), a string, or an object or array (a `Map` with `String`
  keys or a `List` inline). Every context receives the same value, and a value read as another type
  returns the in-code default value, as it does against ConfigDirector. With neither a file nor
  values, every config returns its in-code default value.
- An offline client is ready as soon as `initialize()` returns, and fires `onClientReady` once. A
  value it serves is evaluated with the reason `FOUND_MATCH`. A watch registered before
  `initialize()` is called once with the offline value; calling `initialize()` again loads the
  values, and reads the file, again.
- `ConfigDirector.client(Consumer<ClientOptions>)` builds a client without a server SDK key, which
  only offline mode allows, and `ConfigDirector.client(String, Consumer<ClientOptions>)` accepts a
  null or blank key in offline mode. Every other mode still requires the key and throws
  `ConfigDirectorValidationException` without one.
- `ConfigDirectorInitializationException`, thrown by `initialize()` when an offline client cannot
  load its values: the file is missing, unreadable, not a JSON object or holds a value such as
  `null`; an inline value is null or of another type; both a file and values were given; or either
  was given in `STREAMING` or `POLLING` mode. The client stays not ready, and opens no connection. A
  client that was ready keeps the values it loaded before.

### Changed

- In offline mode, `ConnectionOptions.Builder.build()` no longer checks the timeout, the polling
  interval or the URL, and `initialize(Duration)` ignores its argument, since an offline client
  uses none of them.
- `ConfigDirector.client(null)` no longer compiles, because `null` now matches both one-argument
  forms. `ConfigDirector.client((String) null)` throws `ConfigDirectorValidationException` as
  before.

## [1.9.0] - 2026-10-14

### Added

- Contexts can say what kind of entity they represent: `Context.Builder.kind(String)` sets it and
  `Context.kind()` returns it, for example `device`, `organization` or `tenant`. Leaving it out, or
  setting null, means `user`, and `kind()` then returns null. A kind has 1 to 64 characters, using
  only lowercase letters, digits, `-` and `_`, and is used exactly as given, without trimming or
  changing its case.
- Targeting rules and segments can match on a context's kind. Percentage rollouts give contexts of
  other kinds assignments of their own, while `user` contexts keep the ones they have today.
- A context with an invalid kind never makes the SDK throw, and building one never fails. Getters,
  watchers and `getAllConfigs` evaluate exactly as if no context had been supplied, and
  `ConfigEvaluation.context()` is null. The SDK logs an error through the configured logger for each
  distinct invalid kind once per telemetry flush interval; past 20 distinct kinds in an interval it
  logs once that further kinds are not logged individually. Once telemetry stops, after a fatal
  response or `close()`, the interval no longer resets: each of the first 20 distinct invalid kinds
  is logged once for the rest of the client's life, followed by that same single notice.
- Telemetry reports how many evaluations were given a context with an invalid kind, with a sample of
  each kind cut to 128 characters, at most 20 samples per report, and never the context's
  identifier, name or traits. Captured contexts are reported per kind and identifier, so user `42`
  and device `42` are reported separately, and evaluation events carry the context's kind.

### Changed

- `Context.equals`, `hashCode` and `toString` include the kind. `toString` now reads
  `Context[id=…, kind=…, name=…, traits=…, anonymous=…]`, with `kind=null` for a context without a
  kind, and a context without a kind is not equal to one whose kind is `user`, although both
  evaluate the same.

## [1.8.1] - 2026-10-05

### Fixed

- A segment change now reaches watchers. When an update from the server carries a segment, the
  watchers of every config whose targeting rules use that segment are called with the newly
  evaluated value, and `ConfigsUpdatedEvent.keys()` lists those configs beside the configs the
  update carried. Before, editing a segment or one of its environment overrides changed the values
  served without calling any watcher, and `onConfigsUpdated` handlers received no keys.

## [1.8.0] - 2026-10-04

### Added

- Targeting rules can now use segments. The SDK reads the `segments` section of the server payload
  and evaluates segment conditions (`in` / `not in` a segment) locally, combined by AND with the
  rule's other conditions as every condition already is. Segments received in a full update
  replace the ones held, and a delta adds to them. ConfigDirector only sends rules with segment
  conditions to SDK versions that evaluate them, so upgrading is what makes rules that use segments
  apply to this application.

### Changed

- The artifact is now published as `com.configdirector:server-sdk` from
  `https://maven.configdirector.com`, instead of as `com.configdirector:configdirector-server-sdk`
  on Maven Central, where its last version is 1.7.0. Upgrading means adding the repository to the
  build and changing the artifactId; the README shows both.

## [1.7.0] - 2026-10-01

### Added

- An in-memory connection, `com.configdirector.internal.client.InMemoryConnection`, that builds a
  real client over an in-memory transport with telemetry switched off, for the upcoming
  `configdirector-server-sdk-testing` artifact. It is internal: use it through that artifact.
- `ConfigsUpdatedEvent.removedKeys()`: the keys a full update no longer carried, sorted, so a
  handler can tell a config that was removed from one that was updated. `keys()` still lists only
  the keys the update carried. The one-argument `ConfigsUpdatedEvent(List<String> keys)`
  constructor is kept, so existing calls compile; a record pattern over the single component does
  not.

### Fixed

- `getInteger` and `watchInteger` now return the default value with reason `INVALID_NUMBER` for a
  whole number outside the `int` range, as the Android SDK does. Before, the value wrapped around
  silently with reason `FOUND_MATCH`, so `3000000000` read as `-1294967296`. `getValue` with a `Long`
  default still reads such values.
- A watch on a config that a full update no longer carries is now called with its default value,
  as Swift and Flutter already did. Before, the config silently stopped being served and the watch
  kept its last value.

### Changed

- Default a percentage rollout to bucket 0 when there is no context identifier provided, rather than
  randomly assign on each evaluation.
- The polling interval defaults to 5 minutes with a minimum of 60 seconds. A `pollingInterval`
  below the minimum is now raised to the minimum with a warning when a polling client is built,
  instead of `ConnectionOptions.Builder.build()` throwing. `ConnectionOptions.pollingInterval()`
  returns the value as configured.

## [1.6.1] - 2026-09-26

### Fixed

- The telemetry report now carries the application name and version given through
  `ClientOptions.metadata`, as the config requests already did, so the dashboard can show the
  SDK's activity per application in its activity graphs.

## [1.6.0] - 2026-09-25

### Added

- `EvaluationReason.TYPE_MISMATCH`, reported when a config holds a type the default did not ask
  for. It is spelled `type-mismatch` on the wire, as the other SDKs already spell it.

### Changed

- A boolean, integer, or float config requested as a `String` now evaluates to the default value
  with the `TYPE_MISMATCH` reason, instead of the value's text with `FOUND_MATCH`. Reading a JSON
  config as a `String` still returns its raw document.

## [1.5.0] - 2026-09-23

### Fixed

- Fix bug in conditional rule evaluation incorrectly evaluating multiple conditions in an OR instead of AND.

## [1.4.0] - 2026-09-21

### Changed

- Allow consuming SDKs, like the OpenFeature provider, to adjust the SDK identity used to identify against the SDK server.

## [1.3.0] - 2026-09-20

### Fixed

- HTTP 429 response codes from the SDK server are no longer treated as a fatal error. These need to be handled as transient errors so the client continues to retry and reconnects once the rate limit is cleared.

## [1.2.0] - 2026-09-05

### Changed

- The polling interval defaults to 5 minutes, up from 60 seconds, and `ConnectionOptions` now
  refuses an interval shorter than 60 seconds at build time.

## [1.1.0] - 2026-08-31

### Added

- A watch per type, mirroring the getters: `watchBoolean`, `watchString`, `watchInteger`,
  `watchDouble`, `watchJsonObject` and `watchJsonArray`. Each comes in the same two forms the
  getters do, with and without a `Context`, and hands the callback a value already in its own type
  rather than one the caller has to narrow.

### Deprecated

- `watch(String, T, Consumer<T>)` and `watch(String, T, Consumer<T>, Context)`, replaced by the
  typed watches above. They still work and are not scheduled for removal; a `Long` or `Float`
  default, which no typed watch covers, still goes through them.

## [1.0.0] - 2026-08-24

### Added

- `ConfigDirector.client(...)`, building a `ConfigDirectorClient` that is safe to share across
  threads. Building one makes no network calls; `initialize()` connects and waits for the first
  config state, bounded either by the configured timeout or by one passed to it.
- Typed getters — `getBoolean`, `getString`, `getInteger`, `getDouble`, `getJsonObject`,
  `getJsonArray` — plus a generic `getValue` that takes its type from the default. Each comes with
  and without a `Context`. A getter returns its default rather than throwing, whether the config is
  unknown, the server unreachable, or the value will not coerce.
- `Context`, carrying `id`, `name`, `traits` and `anonymous` for targeting rules to evaluate
  against, and `Metadata` of `appName` and `appVersion`, which rules can also reference.
- Three connection modes, selected through `ConnectionOptions`: `STREAMING` over server-sent
  events, `POLLING` on an interval, and `ONE_TIME`. Streaming reconnects on its own with a backoff
  capped just under ten minutes, and stops on an unrecoverable status.
- `watch`, `unwatch` and `unwatchAll`, calling back with the newly evaluated value whenever an
  update carries the key.
- `onClientReady`, `onConfigsUpdated` and `onConfigEvaluated`, each returning a `Subscription` that
  cancels the registration. `onConfigEvaluated` publishes every evaluation, including those that
  returned the caller's default, with an `EvaluationReason` saying which it was.
- `getAllConfigs`, evaluating every config the SDK holds — or a named subset — for handing to a
  client SDK to hydrate with. It records no telemetry, since the receiving SDK reports its own
  evaluations.
- Telemetry that aggregates evaluations and reports them off the calling thread, so reading a
  config never waits on the network. `TelemetryOptions` tunes the queue limit and flush interval.
- `close()` and `close(Duration)`. The timed form spends one budget on the whole shutdown rather
  than a separate timeout per step, so it is safe to call from a shutdown hook running under a
  container's termination grace period.
- SLF4J logging under the `com.configdirector` logger, or a `Logger` of your own through
  `ClientOptions.logger`.
- Java 17 bytecode, verified against the Java 17 API rather than merely targeted at it, published
  with an `Automatic-Module-Name` of `com.configdirector`.
