package com.configdirector.internal.client;

import com.configdirector.ClientReadyEvent;
import com.configdirector.ConfigDirectorClient;
import com.configdirector.ConfigDirectorValidationException;
import com.configdirector.ConfigEvaluatedEvent;
import com.configdirector.ConfigEvaluation;
import com.configdirector.ConfigState;
import com.configdirector.ConfigType;
import com.configdirector.ConfigsUpdatedEvent;
import com.configdirector.ConnectionOptions;
import com.configdirector.Context;
import com.configdirector.EvaluationReason;
import com.configdirector.Metadata;
import com.configdirector.Subscription;
import com.configdirector.TelemetryOptions;
import com.configdirector.TrackOptions;
import com.configdirector.internal.ContextKinds;
import com.configdirector.internal.PollingIntervals;
import com.configdirector.internal.SdkIdentity;
import com.configdirector.internal.evaluation.ConditionalRule;
import com.configdirector.internal.evaluation.Config;
import com.configdirector.internal.evaluation.ConfigEvaluator;
import com.configdirector.internal.evaluation.EvaluationContext;
import com.configdirector.internal.evaluation.Segment;
import com.configdirector.internal.evaluation.SegmentCondition;
import com.configdirector.internal.evaluation.ServedConfig;
import com.configdirector.internal.telemetry.DiscardingTelemetryCollector;
import com.configdirector.internal.telemetry.InvalidContextRecording;
import com.configdirector.internal.telemetry.InvalidContextSubmissions;
import com.configdirector.internal.telemetry.ScheduledTelemetryCollector;
import com.configdirector.internal.telemetry.TelemetryCollector;
import com.configdirector.internal.telemetry.TelemetryCollectorFactory;
import com.configdirector.internal.telemetry.TelemetryCollectorOptions;
import com.configdirector.internal.telemetry.TelemetryValue;
import com.configdirector.internal.telemetry.TrackedEventAdmission;
import com.configdirector.internal.transport.ConfigBundle;
import com.configdirector.internal.transport.HttpClient;
import com.configdirector.internal.transport.LiveConnectionMode;
import com.configdirector.internal.transport.Transport;
import com.configdirector.internal.transport.TransportFactory;
import com.configdirector.internal.transport.TransportOptions;
import com.configdirector.internal.transport.Transports;
import com.configdirector.internal.value.ParseResult;
import com.configdirector.internal.value.ValueParser;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;

public final class DefaultConfigDirectorClient implements ConfigDirectorClient {

  private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

  // The longest timeout OkHttp accepts. ConnectionOptions bounds the one it carries; this bounds
  // the one a caller hands straight to initialize. Past it OkHttp rejects the request, which
  // initialization would otherwise report only as a client that never becomes ready.
  private static final Duration LONGEST_TIMEOUT = Duration.ofMillis(Integer.MAX_VALUE);

  private static final TrackOptions NO_TRACK_OPTIONS = TrackOptions.builder().build();

  private final Logger logger;
  private final Metadata metadata;
  private final ConnectionOptions connection;
  private final ConnectionPlan plan;
  private final HttpClient http;
  private final ConfigEvaluator evaluator;
  private final Transport transport;
  private final TelemetryCollector telemetry;

  // ServedDefinitions by whatever replaces config state -- a bundle, or close(). Readers do not take it:
  // they read the snapshot below, which is only ever swapped, never edited in place.
  private final Object lock = new Object();
  private final CountDownLatch ready = new CountDownLatch(1);
  private final Map<String, List<Watcher>> watchers = new ConcurrentHashMap<>();
  private final List<Consumer<ClientReadyEvent>> readyHandlers = new CopyOnWriteArrayList<>();
  private final List<Consumer<ConfigsUpdatedEvent>> updateHandlers = new CopyOnWriteArrayList<>();
  private final List<Consumer<ConfigEvaluatedEvent>> evaluationHandlers = new CopyOnWriteArrayList<>();

  // Null until the first bundle arrives, which is what separates "not ready" from "ready but the
  // server does not know this key". Immutable once published, so a config read is a volatile read
  // and a map lookup -- no lock on the path every getX() call takes.
  private volatile ServedDefinitions served;
  private volatile boolean closed;
  private boolean firstBundleReceived;

  public DefaultConfigDirectorClient(
      String serverSdkKey,
      SdkIdentity identity,
      Metadata metadata,
      ConnectionOptions connection,
      TelemetryOptions telemetry,
      Logger logger) {
    this(
        serverSdkKey,
        identity,
        metadata,
        connection,
        telemetry,
        logger,
        Transports::create,
        ScheduledTelemetryCollector::new);
  }

  DefaultConfigDirectorClient(
      String serverSdkKey,
      SdkIdentity identity,
      Metadata metadata,
      ConnectionOptions connection,
      TelemetryOptions telemetry,
      Logger logger,
      TransportFactory transportFactory,
      TelemetryCollectorFactory telemetryFactory) {
    this.logger = logger;
    this.metadata = metadata == null ? Metadata.empty() : metadata;
    this.connection = connection == null ? ConnectionOptions.defaults() : connection;
    this.plan = ConnectionPlan.of(serverSdkKey, this.connection);
    this.evaluator = new ConfigEvaluator(logger);

    // One pool for every request/response call this client makes -- polling and telemetry both.
    // Owned here so close() releases the connections it opened, rather than leaving them in a pool
    // shared across the process.
    this.http = new HttpClient();
    if (plan instanceof ConnectionPlan.Connect live) {
      Map<String, String> metaContext = metaContext(identity, this.metadata);
      this.transport =
          transportFactory.create(
              live.mode(),
              new TransportOptions(
                  live.serverSdkKey(),
                  live.baseUrl(),
                  identity,
                  metaContext,
                  logger,
                  this::onBundle,
                  http,
                  pollingIntervalToUse(live.mode(), this.connection.pollingInterval())));

      TelemetryOptions telemetryOptions =
          telemetry == null ? TelemetryOptions.defaults() : telemetry;
      this.telemetry =
          telemetryFactory.create(
              new TelemetryCollectorOptions(
                  live.serverSdkKey(),
                  live.baseUrl(),
                  identity,
                  metaContext,
                  logger,
                  http,
                  telemetryOptions.eventQueueLimit(),
                  telemetryOptions.flushInterval(),
                  ScheduledTelemetryCollector.INITIAL_FLUSH_DELAY));
    } else {
      this.transport =
          new OfflineTransport(((ConnectionPlan.StayOffline) plan).source(), this::onBundle);
      this.telemetry = DiscardingTelemetryCollector.INSTANCE;
    }
  }

  private Duration pollingIntervalToUse(LiveConnectionMode mode, Duration configured) {
    if (mode != LiveConnectionMode.POLLING || configured.compareTo(PollingIntervals.MINIMUM) >= 0) {
      return configured;
    }
    logger.warn(
        "[ConfigDirectorClient] pollingInterval of {} is below the minimum of {}. Using {}.",
        configured,
        PollingIntervals.MINIMUM,
        PollingIntervals.MINIMUM);
    return PollingIntervals.MINIMUM;
  }

  @Override
  public void initialize() {
    initialize(connection.timeout());
  }

  @Override
  public void initialize(Duration timeout) {
    if (plan instanceof ConnectionPlan.Connect live) {
      connect(live, timeout);
    } else {
      loadOfflineValues();
    }
  }

  private void loadOfflineValues() {
    raiseIfClosed();
    logger.debug("[ConfigDirectorClient] Initializing in offline mode");
    transport.connect(Duration.ZERO);
  }

  private void connect(ConnectionPlan.Connect live, Duration timeout) {
    if (timeout == null || timeout.isNegative() || timeout.isZero()) {
      throw new ConfigDirectorValidationException(
          "Invalid timeout '" + timeout + "'. The timeout must be a positive duration.");
    }
    if (timeout.compareTo(LONGEST_TIMEOUT) > 0) {
      throw new ConfigDirectorValidationException(
          "Invalid timeout '"
              + timeout
              + "'. It must be no longer than "
              + LONGEST_TIMEOUT.toMillis()
              + "ms (about "
              + LONGEST_TIMEOUT.toDays()
              + " days), which is the longest the HTTP client accepts.");
    }
    raiseIfClosed();
    logger.debug(
        "[ConfigDirectorClient] Initializing in {} mode against {} with a {} timeout",
        live.mode(),
        live.baseUrl(),
        timeout);

    long started = System.nanoTime();
    try {
      transport.connect(timeout);
    } catch (RuntimeException error) {
      logger.error("[ConfigDirectorClient] An error occurred during initialization", error);
      return;
    }

    Duration remaining = timeout.minus(Duration.ofNanos(System.nanoTime() - started));
    if (!remaining.isNegative() && !remaining.isZero()) {
      awaitReady(remaining);
    }

    if (!isReady()) {
      logger.warn(
          "[ConfigDirectorClient] Timed out waiting for initialization after {}. {}",
          timeout,
          live.mode() == LiveConnectionMode.STREAMING
              ? "The client will continue to retry. "
                  + "Configs will return the default value until the connection succeeds."
              : "Since the client was configured without streaming, configs may not update and "
                  + "will always return the default value.");
    }
  }

  @Override
  public boolean isReady() {
    return !closed && served != null;
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public void close() {
    close(CLOSE_TIMEOUT);
  }

  @Override
  public void close(Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    synchronized (lock) {
      if (closed) {
        return;
      }
      closed = true;
      served = null;
    }
    watchers.clear();
    readyHandlers.clear();
    updateHandlers.clear();
    evaluationHandlers.clear();

    // Releases anyone still blocked in initialize().
    ready.countDown();

    // One budget for both waits, so close() costs what it was given rather than the sum of what
    // each step would wait on its own.
    long deadline = System.nanoTime() + Math.max(timeout.toNanos(), 0L);
    transport.close(timeout);
    // Before the pool closes: the last telemetry report needs it still open.
    telemetry.close(remainingUntil(deadline));
    http.close();
    logger.debug("[ConfigDirectorClient] close() has been called, the client is now closed");
  }

  private static Duration remainingUntil(long deadline) {
    long left = deadline - System.nanoTime();
    return left <= 0 ? Duration.ZERO : Duration.ofNanos(left);
  }

  private void awaitReady(Duration timeout) {
    try {
      ready.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void onBundle(ConfigBundle bundle) {
    boolean firstBundle;
    List<String> removedKeys = List.of();
    Map<String, List<Watcher>> affected = new LinkedHashMap<>();
    Map<String, Config> previouslyServed;
    ServedDefinitions published;
    synchronized (lock) {
      if (closed) {
        return;
      }
      ServedDefinitions current = served;
      previouslyServed = current == null ? Map.of() : current.configs();
      Map<String, Config> merged;
      Map<String, Segment> segments;
      if (current == null || bundle.kind() == ConfigBundle.BundleKind.FULL) {
        merged = new LinkedHashMap<>(bundle.configs());
        segments = new LinkedHashMap<>(bundle.segments());
        firstBundle = !firstBundleReceived;
        firstBundleReceived = true;
        if (current != null) {
          removedKeys = keysAbsentFrom(current.configs(), bundle.configs());
        }
      } else {
        // A delta merges onto a copy rather than onto the live map: readers hold a reference to
        // whatever was published last, and it has to stay whole while they walk it.
        merged = new LinkedHashMap<>(current.configs());
        merged.putAll(bundle.configs());
        segments = new LinkedHashMap<>(current.segments());
        segments.putAll(bundle.segments());
        firstBundle = false;
      }
      Map<String, Config> previousConfigsById = current == null ? Map.of() : current.configsById();
      served =
          new ServedDefinitions(
              Collections.unmodifiableMap(merged),
              Collections.unmodifiableMap(segments),
              newestConfigsById(previousConfigsById, merged, bundle.configs()));
      published = served;
    }

    List<String> keys = keysUpdatedBy(bundle, published.configs(), previouslyServed);

    // Snapshotted outside the lock, so a user callback cannot observe the list being edited from
    // under it.
    collectWatchers(keys, affected);
    collectWatchers(removedKeys, affected);

    logger.debug(
        "[ConfigDirectorClient] Config state updated with {} key(s): {}, {} removed: {}",
        keys.size(),
        keys,
        removedKeys.size(),
        removedKeys);
    emit(updateHandlers, new ConfigsUpdatedEvent(keys, removedKeys), "configsUpdated");
    notifyWatchers(affected, published);

    if (firstBundle) {
      ready.countDown();
      emit(readyHandlers, new ClientReadyEvent(), "clientReady");
      logger.debug("[ConfigDirectorClient] Received the initial payload, the client is ready");
    }
  }

  private record ServedDefinitions(
      Map<String, Config> configs,
      Map<String, Segment> segments,
      Map<String, Config> configsById) {

    private static final ServedDefinitions NONE =
        new ServedDefinitions(Map.of(), Map.of(), Map.of());
  }

  private static Map<String, Config> newestConfigsById(
      Map<String, Config> previousConfigsById,
      Map<String, Config> heldConfigs,
      Map<String, Config> receivedConfigs) {
    Set<String> heldConfigIds = new HashSet<>();
    heldConfigs.values().forEach(config -> heldConfigIds.add(config.id()));

    Map<String, Config> newestConfigsById = new HashMap<>(previousConfigsById);
    newestConfigsById.keySet().retainAll(heldConfigIds);
    receivedConfigs.values().forEach(config -> newestConfigsById.put(config.id(), config));
    return Collections.unmodifiableMap(newestConfigsById);
  }

  private static List<String> keysAbsentFrom(
      Map<String, Config> previous, Map<String, Config> updated) {
    List<String> absent = new ArrayList<>();
    for (String key : new TreeMap<>(previous).keySet()) {
      if (!updated.containsKey(key)) {
        absent.add(key);
      }
    }
    return absent;
  }

  private static List<String> keysUpdatedBy(
      ConfigBundle bundle, Map<String, Config> served, Map<String, Config> previouslyServed) {
    Set<String> updated = new TreeSet<>();
    served.forEach(
        (key, definition) -> {
          if (bundle.configs().containsKey(key) || usesAnySegment(definition, bundle.segments())) {
            updated.add(key);
          }
        });
    return List.copyOf(withDependentConfigKeys(updated, served, previouslyServed));
  }

  private static Set<String> withDependentConfigKeys(
      Set<String> updatedKeys, Map<String, Config> served, Map<String, Config> previouslyServed) {
    Set<String> listedKeys = new TreeSet<>(updatedKeys);
    Set<String> newlyListedConfigIds = configIdsUnder(updatedKeys, served);
    newlyListedConfigIds.addAll(configIdsUnder(updatedKeys, previouslyServed));
    while (!newlyListedConfigIds.isEmpty()) {
      Set<String> dependentKeys = new HashSet<>();
      for (Map.Entry<String, Config> entry : served.entrySet()) {
        if (!listedKeys.contains(entry.getKey())
            && hasPrerequisiteOnAnyConfig(entry.getValue(), newlyListedConfigIds)) {
          dependentKeys.add(entry.getKey());
        }
      }
      listedKeys.addAll(dependentKeys);
      newlyListedConfigIds = configIdsUnder(dependentKeys, served);
    }
    return listedKeys;
  }

  private static Set<String> configIdsUnder(Set<String> keys, Map<String, Config> configs) {
    Set<String> configIds = new HashSet<>();
    configs.forEach(
        (key, config) -> {
          if (keys.contains(key)) {
            configIds.add(config.id());
          }
        });
    return configIds;
  }

  private static boolean hasPrerequisiteOnAnyConfig(Config definition, Set<String> configIds) {
    return definition.target().prerequisites().stream()
        .anyMatch(prerequisite -> configIds.contains(prerequisite.configId()));
  }

  private static boolean usesAnySegment(Config definition, Map<String, Segment> segments) {
    return definition.target().rules().stream()
        .filter(ConditionalRule.class::isInstance)
        .map(ConditionalRule.class::cast)
        .flatMap(rule -> rule.conditions().stream())
        .filter(SegmentCondition.class::isInstance)
        .map(SegmentCondition.class::cast)
        .anyMatch(condition -> segments.containsKey(condition.segmentId()));
  }

  private void collectWatchers(Collection<String> keys, Map<String, List<Watcher>> into) {
    for (String key : keys) {
      List<Watcher> entries = watchers.get(key);
      if (entries != null && !entries.isEmpty()) {
        into.put(key, List.copyOf(entries));
      }
    }
  }

  private void notifyWatchers(Map<String, List<Watcher>> affected, ServedDefinitions published) {
    affected.forEach(
        (key, entries) -> {
          for (Watcher watcher : entries) {
            try {
              watcher.notify(
                  evaluate(key, watcher.defaultValue(), watcher.context(), published).value());
            } catch (RuntimeException error) {
              // One faulty watcher must not cost the others their update, and must not take down
              // the transport thread this runs on.
              logger.error("[ConfigDirectorClient] A watcher for {} threw", key, error);
            }
          }
        });
  }

  @Override
  public boolean getBoolean(String configKey, boolean defaultValue) {
    return getBoolean(configKey, defaultValue, null);
  }

  @Override
  public boolean getBoolean(String configKey, boolean defaultValue, Context context) {
    return (Boolean) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public String getString(String configKey, String defaultValue) {
    return getString(configKey, defaultValue, null);
  }

  @Override
  public String getString(String configKey, String defaultValue, Context context) {
    return (String) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public int getInteger(String configKey, int defaultValue) {
    return getInteger(configKey, defaultValue, null);
  }

  @Override
  public int getInteger(String configKey, int defaultValue, Context context) {
    return (Integer) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public double getDouble(String configKey, double defaultValue) {
    return getDouble(configKey, defaultValue, null);
  }

  @Override
  public double getDouble(String configKey, double defaultValue, Context context) {
    return (Double) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public Map<String, Object> getJsonObject(String configKey, Map<String, Object> defaultValue) {
    return getJsonObject(configKey, defaultValue, null);
  }

  @Override
  @SuppressWarnings("unchecked")
  public Map<String, Object> getJsonObject(
      String configKey, Map<String, Object> defaultValue, Context context) {
    return (Map<String, Object>) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public List<Object> getJsonArray(String configKey, List<Object> defaultValue) {
    return getJsonArray(configKey, defaultValue, null);
  }

  @Override
  @SuppressWarnings("unchecked")
  public List<Object> getJsonArray(String configKey, List<Object> defaultValue, Context context) {
    return (List<Object>) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public <T> T getValue(String configKey, T defaultValue) {
    return getValue(configKey, defaultValue, null);
  }

  @Override
  @SuppressWarnings("unchecked")
  public <T> T getValue(String configKey, T defaultValue, Context context) {
    // Safe because every path through the parser returns either the parsed value in the default's
    // own type or the default itself.
    return (T) evaluate(configKey, defaultValue, context).value();
  }

  @Override
  public ConfigEvaluation evaluate(String configKey, Object defaultValue) {
    return evaluate(configKey, defaultValue, null);
  }

  @Override
  public ConfigEvaluation evaluate(String configKey, Object defaultValue, Context context) {
    validateConfigKey(configKey);
    validateDefault(defaultValue);

    ServedDefinitions snapshot = served;
    return evaluate(
        configKey, defaultValue, context, snapshot == null ? ServedDefinitions.NONE : snapshot);
  }

  private ConfigEvaluation evaluate(
      String configKey,
      Object defaultValue,
      Context suppliedContext,
      ServedDefinitions definitions) {
    Context context = acceptedContextOf(suppliedContext);
    Config definition = definitions.configs().get(configKey);
    if (definition == null) {
      EvaluationReason reason =
          isReady() ? EvaluationReason.CONFIG_STATE_MISSING : EvaluationReason.CLIENT_NOT_READY;
      logger.debug(
          "[ConfigDirectorClient] No config state found for {}, returning the default value",
          configKey);
      ConfigEvaluation evaluation =
          new ConfigEvaluation(
              configKey,
              defaultValue,
              true,
              reason,
              TelemetryValue.idFor(defaultValue, null),
              context);
      report(evaluation, defaultValue, null, null, null);
      return evaluation;
    }

    ServedConfig served =
        evaluator.evaluateWithReason(
            definition,
            new EvaluationContext(context, metadata),
            definitions.segments(),
            definitions.configsById());
    ConfigType type = served.state().type();
    ParseResult result = ValueParser.parse(served, defaultValue);
    logger.debug("[ConfigDirectorClient] Evaluated {} to {}", configKey, result.value());
    // The server identifies every value it sends, so the fallback only comes into play for a
    // default returned from here and for a payload that predates value IDs.
    String valueId =
        result.valueId() == null ? TelemetryValue.idFor(result.value(), type) : result.valueId();
    ConfigEvaluation evaluation =
        new ConfigEvaluation(
            configKey,
            result.value(),
            result.usedDefault(),
            result.reason(),
            valueId,
            context,
            result.variation());
    report(evaluation, defaultValue, type, result.ruleId(), result.shareId());
    return evaluation;
  }

  private Context acceptedContextOf(Context suppliedContext) {
    if (ContextKinds.isAccepted(suppliedContext)) {
      return suppliedContext;
    }
    String kindSample = ContextKinds.sampleOf(suppliedContext.kind());
    logInvalidContext(telemetry.recordInvalidContext(kindSample), kindSample);
    return null;
  }

  private void logInvalidContext(InvalidContextRecording recording, String kindSample) {
    switch (recording) {
      case NEW_KIND_SAMPLE ->
          logger.error(
              "[ConfigDirectorClient] Ignored a context with the invalid kind '{}' and evaluated as"
                  + " if no context was supplied. A context kind has 1 to 64 characters, using only"
                  + " lowercase letters, digits, '-' and '_'.",
              kindSample);
      case FIRST_BEYOND_SAMPLE_LIMIT ->
          logger.error(
              "[ConfigDirectorClient] Ignored a context with another invalid kind and evaluated as"
                  + " if no context was supplied. {} different invalid kinds were logged recently,"
                  + " so further invalid kinds are not logged individually.",
              InvalidContextSubmissions.DISTINCT_KIND_SAMPLE_LIMIT);
      case KNOWN_KIND_SAMPLE, BEYOND_SAMPLE_LIMIT -> {}
    }
  }

  private void report(
      ConfigEvaluation evaluation,
      Object defaultValue,
      ConfigType type,
      String ruleId,
      String shareId) {
    telemetry.recordEvaluation(evaluation, defaultValue, type, ruleId, shareId);
    if (!evaluationHandlers.isEmpty()) {
      emit(evaluationHandlers, new ConfigEvaluatedEvent(evaluation), "configEvaluated");
    }
  }

  @Override
  public Map<String, ConfigState> getAllConfigs() {
    return getAllConfigs(null, null);
  }

  @Override
  public Map<String, ConfigState> getAllConfigs(Context context) {
    return getAllConfigs(context, null);
  }

  @Override
  public Map<String, ConfigState> getAllConfigs(Context suppliedContext, List<String> configKeys) {
    Context context = acceptedContextOf(suppliedContext);
    ServedDefinitions snapshot = served;
    if (closed || snapshot == null) {
      return Map.of();
    }
    Map<String, Config> definitions = snapshot.configs();

    // A set, so filtering stays linear in the number of configs rather than scanning the requested
    // keys once per config. Iterating the definitions rather than the request keeps the result in
    // config order and collapses a key asked for twice.
    Set<String> requested = configKeys == null ? null : Set.copyOf(configKeys);
    EvaluationContext evaluationContext = new EvaluationContext(context, metadata);
    Map<String, ConfigState> evaluated = new LinkedHashMap<>();
    definitions.forEach(
        (key, config) -> {
          if (requested == null || requested.contains(key)) {
            evaluated.put(
                key,
                evaluator.evaluate(
                    config, evaluationContext, snapshot.segments(), snapshot.configsById()));
          }
        });
    return evaluated;
  }

  @Override
  public void track(String eventName) {
    track(eventName, null, null);
  }

  @Override
  public void track(String eventName, Context context) {
    track(eventName, context, null);
  }

  @Override
  public void track(String eventName, Context context, TrackOptions options) {
    if (closed || plan instanceof ConnectionPlan.StayOffline) {
      return;
    }

    telemetry.recordTrackedEvent(
        TrackedEventAdmission.of(
            eventName,
            acceptedContextOf(context),
            options == null ? NO_TRACK_OPTIONS : options,
            Instant.now()));
  }

  @Override
  public Subscription watchBoolean(
      String configKey, boolean defaultValue, Consumer<Boolean> onChange) {
    return watchBoolean(configKey, defaultValue, onChange, null);
  }

  @Override
  public Subscription watchBoolean(
      String configKey, boolean defaultValue, Consumer<Boolean> onChange, Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  @Override
  public Subscription watchString(String configKey, String defaultValue, Consumer<String> onChange) {
    return watchString(configKey, defaultValue, onChange, null);
  }

  @Override
  public Subscription watchString(
      String configKey, String defaultValue, Consumer<String> onChange, Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  @Override
  public Subscription watchInteger(String configKey, int defaultValue, Consumer<Integer> onChange) {
    return watchInteger(configKey, defaultValue, onChange, null);
  }

  @Override
  public Subscription watchInteger(
      String configKey, int defaultValue, Consumer<Integer> onChange, Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  @Override
  public Subscription watchDouble(String configKey, double defaultValue, Consumer<Double> onChange) {
    return watchDouble(configKey, defaultValue, onChange, null);
  }

  @Override
  public Subscription watchDouble(
      String configKey, double defaultValue, Consumer<Double> onChange, Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  @Override
  public Subscription watchJsonObject(
      String configKey, Map<String, Object> defaultValue, Consumer<Map<String, Object>> onChange) {
    return watchJsonObject(configKey, defaultValue, onChange, null);
  }

  @Override
  public Subscription watchJsonObject(
      String configKey,
      Map<String, Object> defaultValue,
      Consumer<Map<String, Object>> onChange,
      Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  @Override
  public Subscription watchJsonArray(
      String configKey, List<Object> defaultValue, Consumer<List<Object>> onChange) {
    return watchJsonArray(configKey, defaultValue, onChange, null);
  }

  @Override
  public Subscription watchJsonArray(
      String configKey,
      List<Object> defaultValue,
      Consumer<List<Object>> onChange,
      Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  @Deprecated
  @Override
  public <T> Subscription watch(String configKey, T defaultValue, Consumer<T> onChange) {
    return subscribe(configKey, defaultValue, onChange, null);
  }

  @Deprecated
  @Override
  public <T> Subscription watch(
      String configKey, T defaultValue, Consumer<T> onChange, Context context) {
    return subscribe(configKey, defaultValue, onChange, context);
  }

  private Subscription subscribe(
      String configKey, Object defaultValue, Consumer<?> onChange, Context context) {
    validateConfigKey(configKey);
    validateDefault(defaultValue);
    if (onChange == null) {
      throw new ConfigDirectorValidationException(
          "Invalid callback. The watch callback must accept the new value.");
    }

    Watcher watcher = new Watcher(onChange, defaultValue, context);
    watchers.computeIfAbsent(configKey, key -> new CopyOnWriteArrayList<>()).add(watcher);
    return () -> {
      List<Watcher> entries = watchers.get(configKey);
      if (entries != null) {
        entries.remove(watcher);
      }
    };
  }

  @Override
  public void unwatch(String configKey) {
    watchers.remove(configKey);
  }

  @Override
  public void unwatchAll() {
    watchers.clear();
  }

  @Override
  public Subscription onClientReady(Consumer<ClientReadyEvent> handler) {
    return register(readyHandlers, handler);
  }

  @Override
  public Subscription onConfigsUpdated(Consumer<ConfigsUpdatedEvent> handler) {
    return register(updateHandlers, handler);
  }

  @Override
  public Subscription onConfigEvaluated(Consumer<ConfigEvaluatedEvent> handler) {
    return register(evaluationHandlers, handler);
  }

  private static <E> Subscription register(List<Consumer<E>> handlers, Consumer<E> handler) {
    if (handler == null) {
      throw new ConfigDirectorValidationException("Event handlers must not be null.");
    }
    handlers.add(handler);
    return () -> handlers.remove(handler);
  }

  private <E> void emit(List<Consumer<E>> handlers, E payload, String name) {
    for (Consumer<E> handler : handlers) {
      try {
        handler.accept(payload);
      } catch (RuntimeException error) {
        // A faulty handler must not break the caller.
        logger.error("[ConfigDirectorClient] A handler for {} threw", name, error);
      }
    }
  }

  private void raiseIfClosed() {
    if (isClosed()) {
      throw new ConfigDirectorValidationException(
          "This client has been closed and can no longer be used. Create a new one instead.");
    }
  }

  private static void validateConfigKey(String configKey) {
    if (configKey == null || configKey.isBlank()) {
      throw new ConfigDirectorValidationException(
          "Invalid config key. The config key must be a non-empty string.");
    }
  }

  private static void validateDefault(Object defaultValue) {
    if (defaultValue == null) {
      throw new ConfigDirectorValidationException(
          "Invalid default value. The default value for a config must not be null.");
    }
    if (!(defaultValue instanceof Boolean
        || defaultValue instanceof String
        || defaultValue instanceof Integer
        || defaultValue instanceof Long
        || defaultValue instanceof Double
        || defaultValue instanceof Float
        || defaultValue instanceof Map
        || defaultValue instanceof List)) {
      throw new ConfigDirectorValidationException(
          "Invalid default value of type "
              + defaultValue.getClass().getName()
              + ". Supported types are Boolean, String, Integer, Long, Double, Float, Map and List.");
    }
  }

  // The wire format is camelCase, and the server treats every field but the SDK identity as
  // optional, so absent metadata is left out rather than sent as null.
  private static Map<String, String> metaContext(SdkIdentity identity, Metadata metadata) {
    Map<String, String> context = new LinkedHashMap<>();
    context.put("sdkName", identity.name());
    context.put("sdkVersion", identity.version());
    if (metadata.appName() != null) {
      context.put("appName", metadata.appName());
    }
    if (metadata.appVersion() != null) {
      context.put("appVersion", metadata.appVersion());
    }
    return context;
  }

  // Identity comparison keeps two identical watches distinct, so unsubscribing one leaves the
  // other in place.
  private static final class Watcher {

    private final Consumer<?> handler;
    private final Object defaultValue;
    private final Context context;

    Watcher(Consumer<?> handler, Object defaultValue, Context context) {
      this.handler = handler;
      this.defaultValue = defaultValue;
      this.context = context;
    }

    Object defaultValue() {
      return defaultValue;
    }

    Context context() {
      return context;
    }

    @SuppressWarnings("unchecked")
    void notify(Object value) {
      ((Consumer<Object>) handler).accept(value);
    }
  }
}
