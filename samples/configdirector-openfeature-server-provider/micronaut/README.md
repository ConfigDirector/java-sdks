# Micronaut sample (OpenFeature)

A minimal [Micronaut](https://micronaut.io) app using the
[ConfigDirector OpenFeature provider](../../../configdirector-openfeature-server-provider/). It is
the same app as the [micronaut sample for the Java server SDK](../../configdirector-server-sdk/micronaut/)
-- a single `/configs` endpoint that evaluates a handful of configs and returns them as JSON -- with
every value read through an OpenFeature client instead of the ConfigDirector client.

## Running it

```bash
./gradlew :samples:configdirector-openfeature-server-provider:micronaut:run
```

To point it at a real ConfigDirector environment, copy the template and fill in your key:

```bash
cd samples/configdirector-openfeature-server-provider/micronaut
cp .env.example .env
```

`.env` is gitignored — never commit a real key.

Then:

```bash
curl 'http://localhost:3611/configs?id=user-123&plan=pro'
```

```json
{
  "temporary-feature-flag": true,
  "permanent-kill-switch": false,
  "integer-config": 10,
  "day-of-the-week-config": "Friday",
  "json-value-config": {}
}
```

Run the tests with `./gradlew :samples:configdirector-openfeature-server-provider:micronaut:test`. They
swap the provider for the OpenFeature SDK's own `InMemoryProvider`, so nothing from ConfigDirector is
involved, no network is used, and no SDK key is needed. [`TestOpenFeatureFactory`](src/test/java/com/configdirector/samples/openfeature/micronaut/TestOpenFeatureFactory.java)
uses `@Replaces` to swap in an `OpenFeatureAPI` holding it for the application's bean, which is
therefore never built and never registers the ConfigDirector provider.

## Which provider it builds against

By default the sample depends on the released artifact, exactly as your own app would:

```groovy
implementation 'com.configdirector:openfeature-server-provider:1.10.0'
```

The OpenFeature Java SDK and the ConfigDirector Java server SDK come with it as transitive
dependencies.

Pass `-PuseLocalSdk` to build it against
[`configdirector-openfeature-server-provider/`](../../../configdirector-openfeature-server-provider/)
in this repository instead:

```bash
./gradlew :samples:configdirector-openfeature-server-provider:micronaut:run -PuseLocalSdk
```

That is how to try an unreleased change against a real consumer, and CI sets it on every job so a
breaking API change fails here before it ships.

## The provider is registered once

[`OpenFeatureFactory`](src/main/java/com/configdirector/samples/openfeature/micronaut/OpenFeatureFactory.java) registers the provider with OpenFeature when the
application starts and shuts OpenFeature down when it stops. The provider owns one ConfigDirector
client, which holds a connection and the config state, so registering a provider per request would
open a connection every time and serve in-code default values while each one connects.

A Micronaut `@Factory` method is built once and injected everywhere. `@Context` rather than
`@Singleton` builds it with the application context, so connecting happens at startup instead of on
the first request, and `preDestroy = "shutdown"` closes the provider, and with it the
ConfigDirector client, when the context stops:

```java
@Context
@Bean(preDestroy = "shutdown")
public OpenFeatureAPI openFeatureApi(SampleConfiguration configuration) {
  OpenFeatureAPI api = OpenFeatureAPI.getInstance();
  try {
    api.setProviderAndWait(new ConfigDirectorProvider(configuration.getServerKey(), options -> ...));
  } catch (ProviderNotReadyError error) {
    log.warn("Starting on in-code default values until ConfigDirector sends config: {}", error.getMessage());
  }
  return api;
}

@Singleton
public Client openFeatureClient(OpenFeatureAPI api) {
  return api.getClient();
}
```

`setProviderAndWait` blocks until the first config state arrives or the timeout elapses, and throws
`ProviderNotReadyError` when no config arrives in time or ConfigDirector rejects the server SDK key.
The app catches it, logs a warning and still starts, serving the in-code default values it passes
in. After a timeout the provider keeps connecting in the background, and OpenFeature reports the
provider ready once config arrives.

## What else it demonstrates

**The evaluation context is per request.** [`ConfigsController`](src/main/java/com/configdirector/samples/openfeature/micronaut/ConfigsController.java) maps query
parameters onto an OpenFeature `EvaluationContext`. `id` becomes the targeting key, `name` and
`anonymous` map to the attributes of the same name, and anything else becomes an entry in the
`traits` structure, which is where targeting rules look for traits:

```
/configs?id=user-123&name=Ada&plan=pro&region=eu
```

**Evaluation is local.** Every `getBooleanValue()` and friends reads config state the provider
already holds in memory, with no network call on the request path.

**Object values are OpenFeature `Value`s.** A JSON config is read with `getObjectValue`, whose
in-code default value decides the shape: a structure for a JSON object, a list for a JSON array.

**Configuration changes are events.** The sample logs the keys each update carried through
`onProviderConfigurationChanged`.

**Logging is yours to configure.** The sample passes its own SLF4J logger to the provider, so SDK
output lands under `sample.configdirector`. Set `CONFIGDIRECTOR_LOG_LEVEL=DEBUG` to watch every
evaluation as it happens.

## Settings

| Variable                    | Default           | Meaning                                          |
| --------------------------- | ----------------- | ------------------------------------------------ |
| `CONFIGDIRECTOR_SERVER_KEY` | `fake-sample-key` | Your server SDK key. A secret.                   |
| `CONFIGDIRECTOR_BASE_URL`   | _(none)_          | Only when routing through a proxy.               |
| `CONFIGDIRECTOR_MODE`       | `streaming`       | `streaming` or `polling`.                        |
| `CONFIGDIRECTOR_TIMEOUT`    | `3s`              | Initialization timeout, as a Micronaut duration. |
| `CONFIGDIRECTOR_LOG_LEVEL`  | `INFO`            | Set to `DEBUG` to trace evaluations.             |

## Where the `.env` file comes in

**Put `.env` next to this README.** The run task uses the module directory as its working
directory.

Micronaut has no `.env` format of its own, so
[`DotEnvPropertySource`](src/main/java/com/configdirector/samples/openfeature/micronaut/DotEnvPropertySource.java)
reads the file as if its contents were environment variables. It sits between
`application.properties` and the real environment, so a real environment variable still wins over
the file. The test context never runs `Application.main`, so a `.env` on your machine cannot change
what the tests assert.

This sample needs Java 25, because Micronaut 5 ships Java 25 bytecode.

## Running without a server SDK key

Without a valid key ConfigDirector rejects the key, so the provider never receives config state and
every value falls back to the in-code default value this app passes in. The app still starts with
a warning, as it does when it cannot reach ConfigDirector in time, but a rejected key is final: the
provider stops connecting until the app restarts with a valid key.
