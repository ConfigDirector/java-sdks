# Changelog

Changes to `com.configdirector:server-sdk-testing`. Other artifacts published from
this repository keep changelogs of their own.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). This artifact is
released together with `com.configdirector:server-sdk` and always carries the SDK's version, because it
relies on the SDK's internals: a consumer's SDK must be the very same version, which the artifact
checks when a test client is created.

## [Unreleased]

## [1.13.0] - 2026-12-30

### Changed

- Released with `com.configdirector:server-sdk` 1.13.0, which evaluates a config's prerequisites. A
  test client serves the values a test gives it, which have no prerequisites, so its behavior and
  the testing API are unchanged.

## [1.12.0] - 2026-12-15

### Changed

- Released with `com.configdirector:server-sdk` 1.12.0, whose changes are in how a client connects
  to ConfigDirector and sends telemetry. A test client does neither, so its behavior and the testing
  API are unchanged.

## [1.11.1] - 2026-11-07

### Fixed

- `TestClient.trackedEvents()` records a date inside `details` as the ISO 8601 text the SDK sends,
  where the details used to be null.

## [1.11.0] - 2026-11-06

### Added

- `TestClient.trackedEvents()` returns the events the code under test tracked through
  `ConfigDirectorClient.track`, new in `com.configdirector:server-sdk`, in call order, as the new
  `TrackedEvent(name, context, value, details)` record. An event whose name the SDK would not report
  is not recorded, and a value or details the SDK would leave out are null in the record. The limit
  of 1,000 events per telemetry batch does not apply to the record. It is the same list on every
  call: later events are added to it, and a test client shared across tests can `clear()` it.

### Changed

- A test client serves plain values without variations, so `ConfigEvaluation.variation()` is null on
  every evaluation. `evaluate`, new in `com.configdirector:server-sdk`, works on `client()` like
  every other read.

## [1.10.0] - 2026-10-22

### Changed

- Released with `com.configdirector:server-sdk` 1.10.0, which adds offline mode, serving values
  typed by the same rule as a test client. A value a test client cannot encode is now
  reported as "Invalid value for '<key>'" rather than "Invalid test value for '<key>'", and a blank
  key as "The key of a value must be a non-empty string". The testing API is unchanged.

## [1.9.0] - 2026-10-14

### Changed

- Released with `com.configdirector:server-sdk` 1.9.0, which adds context kinds. Test clients
  evaluate `Context.kind()` like a production client, and a context with an invalid kind exactly as
  if no context had been supplied, with `ConfigEvaluation.context()` null. Since a test client sends
  no telemetry, every read given a context with an invalid kind logs an error, rather than each
  invalid kind once per telemetry flush interval. The testing API is unchanged.

## [1.8.1] - 2026-10-05

### Changed

- Released with `com.configdirector:server-sdk` 1.8.1, in which a segment change reaches watchers.
  The testing API is unchanged.

## [1.8.0] - 2026-10-04

### Changed

- The artifact is now published as `com.configdirector:server-sdk-testing` from
  `https://maven.configdirector.com`, instead of as
  `com.configdirector:configdirector-server-sdk-testing` on Maven Central, where its last version is
  1.7.0. Upgrading means adding the repository to the build and changing the artifactId; the README
  shows both.

## [1.7.0] - 2026-10-01

### Added

- `ConfigDirectorTesting.createTestClient`, returning a `TestClient` whose `client()` is a real
  `ConfigDirectorClient` connected to an in-memory server that the test controls: `setValue`,
  `setJsonValue`, `removeValue`, `replaceValues`, `holdInitialization`, `completeInitialization`,
  and `failInitialization`. No network connection is opened and no telemetry is sent.
- `ConfigDirectorTestExtension`, a JUnit Jupiter extension that creates one test client per test,
  seeds it from the repeatable `@BooleanConfigValue`, `@IntegerConfigValue`, `@FloatConfigValue`,
  `@StringConfigValue`, and `@JsonConfigValue` annotations on the test class and method, resolves
  `TestClient` and `ConfigDirectorClient` parameters, and closes the client after the test. It
  works with JUnit 5.10 or newer and JUnit 6.
