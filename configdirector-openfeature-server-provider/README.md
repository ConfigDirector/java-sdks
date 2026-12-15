# ConfigDirector OpenFeature Java Server Provider

[![Actions Status][ci-badge]][ci] [![Latest version][version-badge]][maven-repository]

[OpenFeature](https://openfeature.dev) Java server provider for
[ConfigDirector](https://www.configdirector.com), published to the ConfigDirector Maven repository
as `com.configdirector:openfeature-server-provider`. It wraps the
[ConfigDirector Java server SDK](../configdirector-server-sdk/) and requires Java 17 or newer.

## Installation

The provider is published to the ConfigDirector Maven repository, `https://maven.configdirector.com`.
Add the repository to your build once, next to `mavenCentral()`, then add the dependency. If your
build declares its repositories in `settings.gradle` or `settings.gradle.kts` under
`dependencyResolutionManagement`, the repository block goes there instead. The repository, the
signing key and how to verify what it serves are described at
https://docs.configdirector.com/sdks/maven-repository.

Gradle, Kotlin DSL:

```kotlin
repositories {
    mavenCentral()
    exclusiveContent {
        forRepository {
            maven {
                name = "ConfigDirector"
                url = uri("https://maven.configdirector.com")
            }
        }
        filter {
            includeGroup("com.configdirector")
        }
    }
}

dependencies {
    implementation("com.configdirector:openfeature-server-provider:1.10.0")
}
```

Gradle, Groovy DSL:

```groovy
repositories {
    mavenCentral()
    exclusiveContent {
        forRepository {
            maven {
                name = 'ConfigDirector'
                url = 'https://maven.configdirector.com'
            }
        }
        filter {
            includeGroup 'com.configdirector'
        }
    }
}

dependencies {
    implementation 'com.configdirector:openfeature-server-provider:1.10.0'
}
```

Maven:

```xml
<repositories>
  <repository>
    <id>configdirector</id>
    <url>https://maven.configdirector.com</url>
    <releases><enabled>true</enabled></releases>
    <snapshots><enabled>false</enabled></snapshots>
  </repository>
</repositories>

<dependency>
  <groupId>com.configdirector</groupId>
  <artifactId>openfeature-server-provider</artifactId>
  <version>1.10.0</version>
</dependency>
```

The OpenFeature Java SDK (`dev.openfeature:sdk`) and the ConfigDirector Java server SDK come with it
as transitive dependencies.

## Retrieve a value

```java
import com.configdirector.openfeature.ConfigDirectorProvider;
import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.OpenFeatureAPI;

// The server SDK key is a secret. Do not commit it to your source code.
OpenFeatureAPI api = OpenFeatureAPI.getInstance();
api.setProviderAndWait(new ConfigDirectorProvider("YOUR-SERVER-SDK-KEY"));
Client client = api.getClient();

boolean newCheckout = client.getBooleanValue("new-checkout", false);
```

`setProviderAndWait` waits up to the connection timeout, 3 seconds by default, for config to arrive. If none arrives in time, or ConfigDirector rejects the server SDK key, it throws `dev.openfeature.sdk.exceptions.ProviderNotReadyError` and OpenFeature reports the `ERROR` state. A rejection fails it without waiting for the timeout. Evaluations then return their in-code default values with `PROVIDER_NOT_READY`. The provider keeps connecting either way, after a rejection first within a minute, then at growing waits of up to an hour, and OpenFeature reports `READY` once config arrives.

To start without waiting for ConfigDirector, call `api.setProvider` instead, which initializes the provider in the background, or catch the exception:

```java
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;

try {
  api.setProviderAndWait(new ConfigDirectorProvider("YOUR-SERVER-SDK-KEY"));
} catch (ProviderNotReadyError error) {
  log.warn("Starting on in-code default values until ConfigDirector sends config: {}", error.getMessage());
}
```

Full details are in the [official documentation](https://docs.configdirector.com/sdks/openfeature/java).

## Test your code

Tests of code that reads flags through OpenFeature swap the provider for the in-memory one the
OpenFeature Java SDK ships, `InMemoryProvider`, so the test controls the values and nothing from
ConfigDirector is involved:

```java
import dev.openfeature.sdk.providers.memory.Flag;
import dev.openfeature.sdk.providers.memory.InMemoryProvider;

Map<String, Flag<?>> flags = new HashMap<>();
flags.put("new-checkout", Flag.builder().variant("on", true).variant("off", false).defaultVariant("on").build());
InMemoryProvider provider = new InMemoryProvider(flags);
api.setProviderAndWait(provider);

assertTrue(client.getBooleanValue("new-checkout", false));

provider.updateFlags(Map.of(
    "new-checkout", Flag.builder().variant("on", true).variant("off", false).defaultVariant("off").build()));
assertFalse(client.getBooleanValue("new-checkout", true));
```

Full details are in the
[testing section of the official documentation](https://docs.configdirector.com/sdks/openfeature/java#test-your-code).

## Documentation

Refer to the [official documentation for the OpenFeature Java provider](https://docs.configdirector.com/sdks/openfeature/java).

There is also [a quickstart guide for ConfigDirector and any of our SDKs](https://docs.configdirector.com/getting-started/quickstart).

## Sample apps

[`samples/configdirector-openfeature-server-provider/`](../samples/configdirector-openfeature-server-provider/)
holds small, runnable applications built on this provider, one each for Spring Boot, Micronaut and
Quarkus. Start with
[`spring-boot`](../samples/configdirector-openfeature-server-provider/spring-boot/):

```bash
./gradlew :samples:configdirector-openfeature-server-provider:spring-boot:bootRun
```

## Getting Help

- [Ask a question in Discussions](https://github.com/orgs/ConfigDirector/discussions)
- [Contact support](https://www.configdirector.com/support)

[//]: # "links"
[ci-badge]: https://github.com/ConfigDirector/java-sdks/actions/workflows/configdirector-server-sdk.yml/badge.svg
[ci]: https://github.com/ConfigDirector/java-sdks/actions/workflows/configdirector-server-sdk.yml
[version-badge]: https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fmaven.configdirector.com%2Fcom%2Fconfigdirector%2Fopenfeature-server-provider%2Fmaven-metadata.xml&label=maven
[maven-repository]: https://docs.configdirector.com/sdks/maven-repository
