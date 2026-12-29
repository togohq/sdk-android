# Changelog

Every notable change to the Togo AI Android SDK, `ai.togohq:sdk-android`. The format is
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the library follows
[Semantic Versioning](https://semver.org/): each version is published to
`https://maven.togohq.ai` and tagged in this repository.

## [1.5.0] - 2026-12-29

Version 1.5.0 improves experiment fetching and session handling for consistent results.

### Added

- Every experiment is now fetched in one request when the app comes to the foreground and when the
  identity changes.

### Fixed

- **`getExperiment()`** now keeps answering `not_found` for the rest of the session for an experiment
  the server did not return, so a later fetch cannot record an exposure under a different answer.

## [1.4.1] - 2026-12-05

Version 1.4.1 ensures no event ID is returned when consent is denied, aligning with other SDKs.

### Fixed

- **`track()`, `identify()`, and `setPersonProperties()`** now return no event ID when consent is
  denied, preventing misleading IDs for events that are not sent.

## [1.4.0] - 2026-12-05

Version 1.4.0 introduces event ID returns and Kotlin 2.1 compatibility.

### Added

- **`track()`, `identify()`, and `setPersonProperties()`** now return the event's ID, allowing
  precise event tracking.

### Changed

- The documentation now specifies that an app written in Kotlin requires version 2.1 or later.
- The reference page documents the event ID return for `track()`, `identify()`, and
  `setPersonProperties()`.

### Fixed

- **`identify()`** no longer waits on the SDK's thread or throws an `InterruptedException`.
- An app using Kotlin 2.1 can now compile against the SDK, resolving previous compatibility issues.

### Migration

Update Kotlin code to handle event ID return from `track()`, `identify()`, and
`setPersonProperties()`.

Before:

```kotlin
val result = Togo.identify(id)
```

After:

```kotlin
val result = Togo.identify(id) { /* handle event ID */ }
```

## [1.3.0] - 2026-12-02

Version 1.3.0 follows an endpoint's same-host 307 or 308 redirect, so a custom endpoint behind an
http to https redirect delivers.

### Added

- A **307 or 308 redirect to the same host and port** is followed, the same batch posted again, at
  most three hops. **http to https** on the default ports counts as the same host.

### Changed

- **Any other redirect** (a 301, 302 or 303, another host or port, https to http, or a fourth hop)
  keeps the batch and retries it, and the one warning now names where the redirect points.
- A redirect is **not followed after consent is withdrawn** while the upload is in flight.
- The **`identify()`** documentation says a non-email user id is preferred, not required.

## [1.2.0] - 2026-11-26

Version 1.2.0 introduces experiment management with offline support and improves error handling.

### Added

- **`getExperiment()`** and **`cachedExperiment()`** provide experiment answers with offline
  support, storing responses in `experiments.json`.

### Changed

- The reference documentation now includes **`getExperiment`**, **`cachedExperiment`**, and related
  options.

### Fixed

- **`assignEndpoint`** now logs an error when a non-URL is provided, instead of failing silently.
- A finished experiment's stamp remains ended for the session, preventing incorrect reactivation.
- **`reset()`** now retains experiment entry records on locked devices, preventing duplicate
  entries.

## [1.1.0] - 2026-11-26

Version 1.1.0 introduces TogoWrapper for SDK customization and improves error handling for wrapper
SDKs.

### Added

- **`TogoWrapper.set()`** allows a wrapper SDK to set its name and version for every event,
  enhancing SDK customization.

### Changed

- The documentation now includes **`TogoWrapper`** as part of the SDK's public surface, detailing
  its usage and limitations.

### Fixed

- Improved error handling in **`SdkIdentity.wrapper`** to refuse unknown wrapper names and null
  values with a log line.

## [1.0.0] - 2026-11-24

The first release of the Android SDK introduces core features for app lifecycle management and event
tracking.

### Added

- **`Togo.setup()`** initializes the SDK with configuration options, setting up the app for event
  tracking and lifecycle management.
- **`track()`** allows tracking of custom events, storing them in a durable queue for reliable
  delivery.
- **`identify()`** and **`setPersonProperties()`** manage user identity and properties, supporting
  personalized user experiences.
- **`setConsent()`** and **`getConsent()`** manage user consent for data collection, ensuring
  compliance with privacy regulations.
- **`flush()`** sends queued events to the server, ensuring data is transmitted efficiently.
- The SDK manages app lifecycle events, automatically tracking app installs, updates, and session
  starts.
- A durable queue stores events on disk, ensuring data persistence across app restarts.
- The SDK supports a 256 KiB event size limit and an 8 MiB queue size, managing data efficiently.
- The SDK is compatible with Android 5.0 (API 21) and later, supporting a wide range of devices.
- Semantic versioning is followed from this release onward, ensuring predictable versioning.

### Changed

- **Semantic versioning.** The public API is now stable: from this version on, a breaking change
  ships only in a new major version.
