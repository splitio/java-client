package io.split.client;

import com.google.common.io.Files;
import io.split.auth.DefaultTokenSource;
import io.split.auth.TokenSource;
import io.split.auth.V3AuthTokenFetcher;
import io.split.client.dtos.BearerCredentialsProvider;
import io.split.client.dtos.FallbackTreatmentCalculatorImp;
import io.split.client.dtos.Metadata;
import io.split.client.events.EventsSender;
import io.split.client.events.EventsStorage;
import io.split.client.events.EventsTask;
import io.split.client.events.InMemoryEventsStorage;
import io.split.client.events.NoopEventsStorageImp;
import io.split.client.impressions.AsynchronousImpressionListener;
import io.split.client.impressions.HttpImpressionsSender;
import io.split.client.impressions.ImpressionCounter;
import io.split.client.impressions.ImpressionListener;
import io.split.client.impressions.ImpressionObserver;
import io.split.client.impressions.ImpressionsManager;
import io.split.client.impressions.ImpressionsManagerImpl;
import io.split.client.impressions.ImpressionsSender;
import io.split.client.impressions.ImpressionsStorage;
import io.split.client.impressions.ImpressionsStorageConsumer;
import io.split.client.impressions.ImpressionsStorageProducer;
import io.split.client.impressions.InMemoryImpressionsStorage;
import io.split.client.impressions.PluggableImpressionSender;
import io.split.client.impressions.UniqueKeysTracker;
import io.split.client.impressions.UniqueKeysTrackerImp;
import io.split.client.impressions.strategy.ProcessImpressionDebug;
import io.split.client.impressions.strategy.ProcessImpressionNone;
import io.split.client.impressions.strategy.ProcessImpressionOptimized;
import io.split.client.impressions.strategy.ProcessImpressionStrategy;
import io.split.client.interceptors.ClientKeyInterceptorFilter;
import io.split.client.interceptors.FlagSetsFilter;
import io.split.client.interceptors.FlagSetsFilterImpl;
import io.split.client.interceptors.GzipDecoderResponseInterceptor;
import io.split.client.interceptors.GzipEncoderRequestInterceptor;
import io.split.client.interceptors.SdkMetadataInterceptorFilter;
import io.split.client.largesegments.LargeSegmentContentClient;
import io.split.client.largesegments.LargeSegmentHttpClient;
import io.split.client.largesegments.LargeSegmentRfdClient;
import io.split.client.largesegments.LargeSegmentSynchronizer;
import io.split.client.utils.FileInputStreamProvider;
import io.split.client.utils.FileTypeEnum;
import io.split.client.utils.InputStreamProvider;
import io.split.client.utils.SDKMetadata;
import io.split.client.utils.StaticContentInputStreamProvider;
import io.split.engine.SDKReadinessGates;
import io.split.client.api.SdkEventMetadata;
import io.split.client.lifecycle.SdkEventsManager;
import io.split.client.lifecycle.SdkEventsNotifier;
import io.split.client.lifecycle.SdkInternalEvent;
import io.split.engine.common.ConsumerSyncManager;
import io.split.engine.common.ConsumerSynchronizer;
import io.split.engine.common.LocalhostSyncManager;
import io.split.engine.common.LocalhostSynchronizer;
import io.split.engine.common.SplitAPI;
import io.split.engine.common.SplitTasks;
import io.split.engine.common.SyncManager;
import io.split.engine.common.SyncManagerImp;
import io.split.engine.common.Synchronizer;
import io.split.engine.evaluator.Evaluator;
import io.split.engine.evaluator.EvaluatorImp;
import io.split.engine.experiments.SplitChangeFetcher;
import io.split.engine.experiments.SplitFetcher;
import io.split.engine.experiments.SplitFetcherImp;
import io.split.engine.experiments.SplitParser;
import io.split.engine.experiments.SplitSynchronizationTask;
import io.split.engine.experiments.RuleBasedSegmentParser;
import io.split.engine.segments.SegmentChangeFetcher;
import io.split.engine.segments.SegmentSynchronizationTaskImp;
import io.split.integrations.IntegrationsConfig;
import io.split.service.SplitHttpClientImpl;
import io.split.service.SplitHttpClient;

import io.split.storages.SegmentCache;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import io.split.storages.SegmentCacheConsumer;
import io.split.storages.SegmentCacheProducer;
import io.split.storages.SplitCache;
import io.split.storages.SplitCacheConsumer;
import io.split.storages.SplitCacheProducer;
import io.split.storages.RuleBasedSegmentCache;
import io.split.storages.RuleBasedSegmentCacheProducer;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.enums.OperationMode;
import io.split.storages.memory.InMemoryCacheImp;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import io.split.storages.memory.SegmentCacheInMemoryImpl;
import io.split.storages.memory.RuleBasedSegmentCacheInMemoryImp;
import io.split.storages.pluggable.adapters.UserCustomEventAdapterProducer;
import io.split.storages.pluggable.adapters.UserCustomImpressionAdapterConsumer;
import io.split.storages.pluggable.adapters.UserCustomImpressionAdapterProducer;
import io.split.storages.pluggable.adapters.UserCustomSegmentAdapterConsumer;
import io.split.storages.pluggable.adapters.UserCustomSplitAdapterConsumer;
import io.split.storages.pluggable.adapters.UserCustomTelemetryAdapterProducer;
import io.split.storages.pluggable.adapters.UserCustomRuleBasedSegmentAdapterConsumer;
import io.split.storages.pluggable.domain.UserStorageWrapper;
import io.split.storages.pluggable.synchronizer.TelemetryConsumerSubmitter;
import io.split.telemetry.storage.InMemoryTelemetryStorage;
import io.split.telemetry.storage.NoopTelemetryStorage;
import io.split.telemetry.storage.TelemetryStorage;
import io.split.telemetry.storage.TelemetryStorageProducer;
import io.split.telemetry.synchronizer.TelemetryInMemorySubmitter;
import io.split.telemetry.synchronizer.TelemetrySyncTask;
import io.split.telemetry.synchronizer.TelemetrySynchronizer;

import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.Credentials;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.cookie.StandardCookieSpec;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.DefaultProxyRoutePlanner;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactory;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactoryBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.ssl.TLS;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.LoggerFactory;
import pluggable.CustomStorageWrapper;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.KeyStore;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.nio.file.Paths;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.ArrayList;

import static io.split.client.utils.SplitExecutorFactory.buildExecutorService;

public class SplitFactoryImpl implements SplitFactory {
    private static final org.slf4j.Logger _log = LoggerFactory.getLogger(SplitFactoryImpl.class);
    private static final String LEGACY_LOG_MESSAGE = "The sdk initialize in localhost mode using Legacy file. The splitFile or "
            +
            "inputStream are not added to the config.";
    private final static long SSE_CONNECT_TIMEOUT = 30000;
    private final static long SSE_SOCKET_TIMEOUT = 70000;

    private final SDKReadinessGates _gates;
    private final ImpressionsManager _impressionsManager;
    private final Evaluator _evaluator;
    private final String _apiToken;

    // Client and Manager
    private final SplitClient _client;
    private final SplitManager _manager;

    // Cache
    private final SplitCacheConsumer _splitCache;
    private final SegmentCacheConsumer _segmentCache;

    private boolean isTerminated = false;
    private final ApiKeyCounter _apiKeyCounter;
    private final TelemetryStorageProducer _telemetryStorageProducer;
    private final TelemetrySynchronizer _telemetrySynchronizer;
    private long _startTime;
    private final SDKMetadata _sdkMetadata;
    private OperationMode _operationMode;

    // Depending on mode are not mandatory
    private final TelemetrySyncTask _telemetrySyncTask;
    private final SegmentSynchronizationTaskImp _segmentSynchronizationTaskImp;
    private final SplitFetcher _splitFetcher;
    private final SplitSynchronizationTask _splitSynchronizationTask;
    private final EventsTask _eventsTask;
    private final SyncManager _syncManager;
    private final SdkEventsManager _eventsManager;
    private SplitHttpClient _splitHttpClient;
    private final UserStorageWrapper _userStorageWrapper;
    private final ImpressionsSender _impressionsSender;
    private final URI _rootTarget;
    private final URI _eventsRootTarget;
    private final UniqueKeysTracker _uniqueKeysTracker;
    private final TokenSource _largeSegmentTokenSource;
    private final LargeSegmentHttpClient _largeSegmentHttpClient;
    private final LargeSegmentRfdClient _largeSegmentRfdClient;
    private final LargeSegmentSynchronizer _largeSegmentSynchronizer;
    private final LargeSegmentConsumerStorage _largeSegmentStorage;
    private final String _largeSegmentStoragePath;
    private final Object _largeSegmentStorageRootLock = new Object();
    private LocalLargeSegmentStorageRoot _largeSegmentStorageRoot;
    private boolean _largeSegmentStorageRootInitialized;
    private boolean _largeSegmentStorageRootClosed;
    private RequestDecorator _requestDecorator;

    // Constructor for standalone mode
    public SplitFactoryImpl(String apiToken, SplitClientConfig config) throws URISyntaxException, IOException {
        _userStorageWrapper = null;
        _operationMode = config.operationMode();
        _startTime = System.currentTimeMillis();
        _apiToken = apiToken;
        _apiKeyCounter = ApiKeyCounter.getApiKeyCounterInstance();
        _apiKeyCounter.add(apiToken);
        _sdkMetadata = createSdkMetadata(config.ipAddressEnabled(), SplitClientConfig.splitSdkVersion);

        TelemetryStorage telemetryStorage = new InMemoryTelemetryStorage();
        _telemetryStorageProducer = telemetryStorage;

        if (config.blockUntilReady() == -1) {
            // BlockUntilReady not been set
            _log.warn(
                    "no setBlockUntilReadyTimeout parameter has been set - incorrect control treatments could be logged” "
                            +
                            "if no ready config has been set when building factory");
        }

        // SDKReadinessGates
        _gates = new SDKReadinessGates();

        _requestDecorator = new RequestDecorator(config.customHeaderDecorator());
        _largeSegmentStoragePath = config.largeSegments().storagePath();
        boolean largeSegmentsMemory = config.largeSegments().enabled()
                && LargeSegmentsConfig.ENGINE_MEMORY.equals(config.largeSegments().engine());
        boolean largeSegmentsSqlite = config.largeSegments().enabled()
                && LargeSegmentsConfig.ENGINE_SQLITE.equals(config.largeSegments().engine())
                && SqliteEngineAvailability.unavailableLabel() == null;
        boolean largeSegmentsActive = largeSegmentsMemory || largeSegmentsSqlite;
        SSLContext sslContext = config.alternativeHTTPModule() == null || largeSegmentsActive
                ? buildSSLContext(config)
                : null;
        // HttpClient
        if (config.alternativeHTTPModule() == null) {
            _splitHttpClient = buildSplitHttpClient(apiToken, config, _sdkMetadata, _requestDecorator, sslContext);
        } else {
            _splitHttpClient = config.alternativeHTTPModule().createClient(apiToken, _sdkMetadata, _requestDecorator);
        }

        // Roots
        _rootTarget = URI.create(config.endpoint());
        _eventsRootTarget = URI.create(config.eventsEndpoint());

        // Cache Initialisations
        SegmentCache segmentCache = new SegmentCacheInMemoryImpl();
        RuleBasedSegmentCache ruleBasedSegmentCache = new RuleBasedSegmentCacheInMemoryImp();
        FlagSetsFilter flagSetsFilter = new FlagSetsFilterImpl(config.getSetsFilter());
        SplitCache splitCache = new InMemoryCacheImp(flagSetsFilter);
        LargeSegmentConsumerStorage largeSegmentStorage = null;
        TokenSource largeSegmentTokenSource = null;
        LargeSegmentHttpClient largeSegmentHttpClient = null;
        LargeSegmentRfdClient largeSegmentRfdClient = null;
        LargeSegmentSynchronizer largeSegmentSynchronizer = null;
        if (largeSegmentsActive) {
            largeSegmentTokenSource = new DefaultTokenSource(
                    new V3AuthTokenFetcher(_splitHttpClient, config.authServiceURL(), _telemetryStorageProducer));
            if (largeSegmentsMemory) {
                largeSegmentStorage = new InMemoryLargeSegmentStorage(config.largeSegments().memoryMaxKeys());
            } else {
                largeSegmentStorage = new SqliteLargeSegmentStorage(this::largeSegmentStorageRoot,
                        largeSegmentTokenSource, config.largeSegments().verification(),
                        config.largeSegments().fullCheckInterval(), config.largeSegments().fullCheckIntervalMillis(),
                        config.largeSegments().preferSqliteArtifact(), config.largeSegments().minFreeDiskBytes(),
                        config.getThreadFactory());
            }
            largeSegmentHttpClient = new LargeSegmentHttpClient(buildLargeSegmentsHttpClient(config, sslContext),
                    largeSegmentTokenSource, _requestDecorator, _telemetryStorageProducer);
            largeSegmentRfdClient = new LargeSegmentRfdClient(_rootTarget, largeSegmentHttpClient);
            largeSegmentSynchronizer = new LargeSegmentSynchronizer(_telemetryStorageProducer,
                    (LargeSegmentProducerStorage) largeSegmentStorage, largeSegmentRfdClient,
                    new LargeSegmentContentClient(largeSegmentHttpClient, _rootTarget), largeSegmentHttpClient,
                    config.largeSegments().maxConcurrentSyncs(), config.largeSegments().maxConcurrentFetches(),
                    TimeUnit.SECONDS.toMillis(config.featuresRefreshRate()), config.getThreadFactory());
        }
        _largeSegmentSynchronizer = largeSegmentSynchronizer;
        _largeSegmentStorage = largeSegmentStorage;
        if (largeSegmentTokenSource != null) {
            largeSegmentTokenSource.onRefresh(() -> {
                _telemetryStorageProducer.recordTokenRefreshes();
                _largeSegmentSynchronizer.onTokenRefresh();
            });
        }
        _largeSegmentTokenSource = largeSegmentTokenSource;
        _largeSegmentHttpClient = largeSegmentHttpClient;
        _largeSegmentRfdClient = largeSegmentRfdClient;
        ImpressionsStorage impressionsStorage = new InMemoryImpressionsStorage(config.impressionsQueueSize());
        _splitCache = splitCache;
        _segmentCache = segmentCache;
        _telemetrySynchronizer = new TelemetryInMemorySubmitter(_splitHttpClient, URI.create(config.telemetryURL()),
                telemetryStorage,
                splitCache, _segmentCache, largeSegmentStorage, telemetryStorage, _startTime);

        // Events manager: must exist (dispatchers registered) before any sync task can start, so SDK_READY can't be lost.
        _eventsManager = SdkEventsManager.create(config.getThreadFactory());
        SdkEventsNotifier notifier = _eventsManager::notifyInternalEvent;

        // Segments
        _segmentSynchronizationTaskImp = buildSegments(config, segmentCache, splitCache, ruleBasedSegmentCache, notifier);

        SplitParser splitParser = new SplitParser();
        RuleBasedSegmentParser ruleBasedSegmentParser = new RuleBasedSegmentParser();
        Runnable largeSegmentDefinitionsChanged = _largeSegmentSynchronizer == null ? null
                : new LargeSegmentDefinitionReconciler(_largeSegmentSynchronizer, splitCache, ruleBasedSegmentCache);
        // SplitFetcher
        _splitFetcher = buildSplitFetcher(splitCache, splitParser, flagSetsFilter,
                ruleBasedSegmentParser, ruleBasedSegmentCache, config.isSdkEndpointOverridden(), notifier,
                largeSegmentDefinitionsChanged);

        // SplitSynchronizationTask
        _splitSynchronizationTask = new SplitSynchronizationTask(_splitFetcher,
                splitCache,
                config.featuresRefreshRate(),
                config.getThreadFactory());

        // ImpressionSender
        _impressionsSender = HttpImpressionsSender.create(_splitHttpClient, URI.create(config.eventsEndpoint()),
                config.impressionsMode(),
                _telemetryStorageProducer);

        // UniqueKeysTracker
        _uniqueKeysTracker = createUniqueKeysTracker(config);

        // Impressions
        _impressionsManager = buildImpressionsManager(config, impressionsStorage, impressionsStorage);

        // EventClient
        EventsStorage eventsStorage = new InMemoryEventsStorage(config.eventsQueueSize(), _telemetryStorageProducer);
        EventsSender eventsSender = EventsSender.create(_splitHttpClient, _eventsRootTarget, _telemetryStorageProducer);
        _eventsTask = EventsTask.create(config.eventSendIntervalInMillis(), eventsStorage, eventsSender,
                config.getThreadFactory());
        _telemetrySyncTask = new TelemetrySyncTask(config.getTelemetryRefreshRate(), _telemetrySynchronizer,
                config.getThreadFactory());

        FallbackTreatmentCalculatorImp fallbackTreatmentCalculatorImp = new FallbackTreatmentCalculatorImp(config.fallbackTreatments());
        // Evaluator
        _evaluator = new EvaluatorImp(splitCache, segmentCache, ruleBasedSegmentCache, fallbackTreatmentCalculatorImp,
                largeSegmentStorage, _largeSegmentSynchronizer == null ? null : _largeSegmentSynchronizer::onCorrupt);

        // SplitClient
        _client = new SplitClientImpl(this,
                splitCache,
                _impressionsManager,
                eventsStorage,
                config,
                _gates,
                _evaluator,
                _telemetryStorageProducer, // TelemetryEvaluation instance
                _telemetryStorageProducer, // TelemetryConfiguration instance
                flagSetsFilter,
                fallbackTreatmentCalculatorImp,
                _eventsManager,
                _largeSegmentSynchronizer
        );

        // SplitManager
        _manager = new SplitManagerImpl(splitCache, config, _gates, _telemetryStorageProducer, notifier,
                _largeSegmentSynchronizer);

        // SyncManager
        SplitTasks splitTasks = SplitTasks.build(_splitSynchronizationTask, _segmentSynchronizationTaskImp,
                _impressionsManager, _eventsTask, _telemetrySyncTask, _uniqueKeysTracker);
        SSLContext sseSslContext = sslContext == null ? buildSSLContext(config) : sslContext;
        SplitAPI splitAPI = SplitAPI.build(_splitHttpClient, buildSSEdHttpClient(apiToken, config, _sdkMetadata, sseSslContext),
                _requestDecorator, _largeSegmentHttpClient);

        _syncManager = SyncManagerImp.build(splitTasks, _splitFetcher, splitCache, splitAPI,
                segmentCache, _gates, _telemetryStorageProducer, _telemetrySynchronizer, config, splitParser,
                ruleBasedSegmentParser, flagSetsFilter, ruleBasedSegmentCache, notifier, _largeSegmentSynchronizer,
                largeSegmentDefinitionsChanged, _largeSegmentTokenSource);
        _syncManager.start();

        // DestroyOnShutDown
        if (config.destroyOnShutDown()) {
            Thread shutdown = new Thread(() -> {
                // Using the full path to avoid conflicting with Thread.destroy()
                SplitFactoryImpl.this.destroy();
            });
            shutdown.setName("split-destroy-worker");
            Runtime.getRuntime().addShutdownHook(shutdown);
        }
    }

    // Constructor for consumer mode
    protected SplitFactoryImpl(String apiToken, SplitClientConfig config, CustomStorageWrapper customStorageWrapper)
            throws URISyntaxException {
        // Variables that are not used in Consumer mode.
        _segmentSynchronizationTaskImp = null;
        _splitFetcher = null;
        _splitSynchronizationTask = null;
        _eventsTask = null;
        _splitHttpClient = null;
        _rootTarget = null;
        _eventsRootTarget = null;
        _largeSegmentTokenSource = null;
        _largeSegmentHttpClient = null;
        _largeSegmentRfdClient = null;
        _largeSegmentSynchronizer = null;
        _largeSegmentStoragePath = null;
        _largeSegmentStorage = null;

        Metadata metadata = new Metadata(config.ipAddressEnabled(), SplitClientConfig.splitSdkVersion);
        _userStorageWrapper = new UserStorageWrapper(customStorageWrapper);
        UserCustomSegmentAdapterConsumer userCustomSegmentAdapterConsumer = new UserCustomSegmentAdapterConsumer(
                customStorageWrapper);
        UserCustomSplitAdapterConsumer userCustomSplitAdapterConsumer = new UserCustomSplitAdapterConsumer(
                customStorageWrapper);
        // TODO migrate impressions sender to Task instead manager and not instantiate
        // Producer here.
        UserCustomImpressionAdapterConsumer userCustomImpressionAdapterConsumer = new UserCustomImpressionAdapterConsumer();
        UserCustomImpressionAdapterProducer userCustomImpressionAdapterProducer = new UserCustomImpressionAdapterProducer(
                customStorageWrapper,
                metadata);
        UserCustomEventAdapterProducer userCustomEventAdapterProducer = new UserCustomEventAdapterProducer(
                customStorageWrapper, metadata);

        _operationMode = config.operationMode();
        _sdkMetadata = createSdkMetadata(config.ipAddressEnabled(), SplitClientConfig.splitSdkVersion);
        _startTime = System.currentTimeMillis();
        _apiToken = apiToken;
        _apiKeyCounter = ApiKeyCounter.getApiKeyCounterInstance();
        _apiKeyCounter.add(apiToken);
        _telemetryStorageProducer = new UserCustomTelemetryAdapterProducer(customStorageWrapper, _sdkMetadata);

        _splitCache = userCustomSplitAdapterConsumer;
        _segmentCache = userCustomSegmentAdapterConsumer;

        if (config.blockUntilReady() == -1) {
            // BlockUntilReady not been set
            _log.warn(
                    "no setBlockUntilReadyTimeout parameter has been set - incorrect control treatments could be logged” "
                            +
                            "if no ready config has been set when building factory");
        }

        // SDKReadinessGates
        _gates = new SDKReadinessGates();

        // Events manager. Consumer mode has no sync engine, so nothing is wired to notify it: SDK_UPDATE is not
        // supported here (spec p.3) and only SDK_READY is produced (FME-5).
        _eventsManager = SdkEventsManager.create(config.getThreadFactory());

        _telemetrySynchronizer = new TelemetryConsumerSubmitter(customStorageWrapper, _sdkMetadata);
        UserCustomRuleBasedSegmentAdapterConsumer userCustomRuleBasedSegmentAdapterConsumer =
                new UserCustomRuleBasedSegmentAdapterConsumer(customStorageWrapper);
        FallbackTreatmentCalculatorImp fallbackTreatmentCalculatorImp = new FallbackTreatmentCalculatorImp(config.fallbackTreatments());
        _evaluator = new EvaluatorImp(userCustomSplitAdapterConsumer, userCustomSegmentAdapterConsumer,
                userCustomRuleBasedSegmentAdapterConsumer, fallbackTreatmentCalculatorImp);
        _impressionsSender = PluggableImpressionSender.create(customStorageWrapper);
        _uniqueKeysTracker = createUniqueKeysTracker(config);
        _impressionsManager = buildImpressionsManager(config, userCustomImpressionAdapterConsumer,
                userCustomImpressionAdapterProducer);
        _telemetrySyncTask = new TelemetrySyncTask(config.getTelemetryRefreshRate(), _telemetrySynchronizer,
                config.getThreadFactory());

        SplitTasks splitTasks = SplitTasks.build(null, null,
                _impressionsManager, null, _telemetrySyncTask, _uniqueKeysTracker);

        // Synchronizer
        Synchronizer synchronizer = new ConsumerSynchronizer(splitTasks);
        FlagSetsFilter flagSetsFilter = new FlagSetsFilterImpl(new HashSet<>());
        if (!config.getSetsFilter().isEmpty()) {
            _log.warn(
                    "FlagSets filter is not applicable for Consumer modes where the SDK does not keep rollout data in sync. FlagSet "
                            +
                            "filter was discarded");
        }
        _client = new SplitClientImpl(this,
                userCustomSplitAdapterConsumer,
                _impressionsManager,
                userCustomEventAdapterProducer,
                config,
                _gates,
                _evaluator,
                _telemetryStorageProducer, // TelemetryEvaluation instance
                _telemetryStorageProducer, // TelemetryConfiguration instance
                flagSetsFilter,
                fallbackTreatmentCalculatorImp,
                _eventsManager
        );

        // SyncManager
        _syncManager = new ConsumerSyncManager(synchronizer);
        _syncManager.start();

        _manager = new SplitManagerImpl(userCustomSplitAdapterConsumer, config, _gates, _telemetryStorageProducer,
                _eventsManager::notifyInternalEvent);
        manageSdkReady(config);
    }

    // Localhost
    protected SplitFactoryImpl(SplitClientConfig config) {
        _userStorageWrapper = null;
        _apiToken = "localhost";
        _apiKeyCounter = ApiKeyCounter.getApiKeyCounterInstance();
        _apiKeyCounter.add("localhost");
        _sdkMetadata = createSdkMetadata(config.ipAddressEnabled(), SplitClientConfig.splitSdkVersion);
        _telemetrySynchronizer = null;
        _telemetrySyncTask = null;
        _eventsTask = null;
        _splitHttpClient = null;
        _impressionsSender = null;
        _rootTarget = null;
        _eventsRootTarget = null;
        _uniqueKeysTracker = null;
        _largeSegmentTokenSource = null;
        _largeSegmentHttpClient = null;
        _largeSegmentRfdClient = null;
        _largeSegmentSynchronizer = null;
        _largeSegmentStoragePath = null;
        _largeSegmentStorage = null;
        _telemetryStorageProducer = new NoopTelemetryStorage();

        SegmentCache segmentCache = new SegmentCacheInMemoryImpl();
        FlagSetsFilter flagSetsFilter = new FlagSetsFilterImpl(config.getSetsFilter());
        SplitCache splitCache = new InMemoryCacheImp(flagSetsFilter);
        RuleBasedSegmentCache ruleBasedSegmentCache = new RuleBasedSegmentCacheInMemoryImp();
        _splitCache = splitCache;
        _gates = new SDKReadinessGates();
        _segmentCache = segmentCache;

        // Events manager: constructed before any sync task starts.
        _eventsManager = SdkEventsManager.create(config.getThreadFactory());
        SdkEventsNotifier notifier = _eventsManager::notifyInternalEvent;

        // SegmentFetcher

        SegmentChangeFetcher segmentChangeFetcher = new LocalhostSegmentFetcherNoop();
        if (config.segmentDirectory() != null) {
            segmentChangeFetcher = new LocalhostSegmentChangeFetcher(config.segmentDirectory());
        }

        _segmentSynchronizationTaskImp = new SegmentSynchronizationTaskImp(segmentChangeFetcher,
                config.segmentsRefreshRate(),
                config.numThreadsForSegmentFetch(),
                segmentCache,
                _telemetryStorageProducer,
                _splitCache,
                config.getThreadFactory(),
                ruleBasedSegmentCache,
                notifier);

        // SplitFetcher
        SplitChangeFetcher splitChangeFetcher = createSplitChangeFetcher(config);
        SplitParser splitParser = new SplitParser();
        RuleBasedSegmentParser ruleBasedSegmentParser = new RuleBasedSegmentParser();

        _splitFetcher = new SplitFetcherImp(splitChangeFetcher, splitParser, splitCache, _telemetryStorageProducer,
                flagSetsFilter, ruleBasedSegmentParser, ruleBasedSegmentCache, notifier);

        // SplitSynchronizationTask
        _splitSynchronizationTask = new SplitSynchronizationTask(_splitFetcher, splitCache,
                config.featuresRefreshRate(), config.getThreadFactory());

        _impressionsManager = new ImpressionsManager.NoOpImpressionsManager();

        SplitTasks splitTasks = SplitTasks.build(_splitSynchronizationTask, _segmentSynchronizationTaskImp,
                _impressionsManager, null, null, null);

        FallbackTreatmentCalculatorImp fallbackTreatmentCalculatorImp = new FallbackTreatmentCalculatorImp(config.fallbackTreatments());
        // Evaluator
        _evaluator = new EvaluatorImp(splitCache, segmentCache, ruleBasedSegmentCache, fallbackTreatmentCalculatorImp);

        EventsStorage eventsStorage = new NoopEventsStorageImp();

        // SplitClient
        _client = new SplitClientImpl(this,
                splitCache,
                _impressionsManager,
                eventsStorage,
                config,
                _gates,
                _evaluator,
                _telemetryStorageProducer, // TelemetryEvaluation instance
                _telemetryStorageProducer, // TelemetryConfiguration instance
                flagSetsFilter,
                fallbackTreatmentCalculatorImp,
                _eventsManager
        );

        // Synchronizer
        Synchronizer synchronizer = new LocalhostSynchronizer(splitTasks, _splitFetcher,
                config.localhostRefreshEnabled());

        // SplitManager
        _manager = new SplitManagerImpl(splitCache, config, _gates, _telemetryStorageProducer, notifier);
        // SyncManager
        _syncManager = new LocalhostSyncManager(synchronizer, _gates, notifier);
        _syncManager.start();

        // DestroyOnShutDown
        if (config.destroyOnShutDown()) {
            Thread shutdown = new Thread(() -> {
                // Using the full path to avoid conflicting with Thread.destroy()
                SplitFactoryImpl.this.destroy();
            });
            shutdown.setName("split-destroy-worker");
            Runtime.getRuntime().addShutdownHook(shutdown);
        }
    }

    @Override
    public SplitClient client() {
        return _client;
    }

    @Override
    public SplitManager manager() {
        return _manager;
    }

    @Override
    public synchronized void destroy() {
        if (isTerminated) {
            return;
        }
        try {
            _log.info("Shutdown called for split");
            _eventsManager.destroy();
            _syncManager.shutdown();
            _log.info("Successful shutdown of syncManager");
            if (OperationMode.STANDALONE.equals(_operationMode)) {
                _telemetryStorageProducer.recordSessionLength(System.currentTimeMillis() - _startTime);
            } else if (OperationMode.CONSUMER.equals(_operationMode)) {
                _userStorageWrapper.disconnect();
            }
        } catch (IOException e) {
            _log.error("We could not shutdown split", e);
        } finally {
            if (_largeSegmentSynchronizer != null) {
                try {
                    _largeSegmentSynchronizer.shutdown();
                } catch (RuntimeException e) {
                    _log.warn("Unable to shutdown large-segment synchronization", e);
                }
            }
            closeLocalStorageRoot();
        }
        _apiKeyCounter.remove(_apiToken);
        isTerminated = true;
    }

    LocalLargeSegmentStorageRoot largeSegmentStorageRoot() {
        synchronized (_largeSegmentStorageRootLock) {
            if (_largeSegmentStorageRootInitialized || _largeSegmentStorageRootClosed
                    || _largeSegmentStoragePath == null) {
                return _largeSegmentStorageRoot;
            }
            _largeSegmentStorageRootInitialized = true;
            try {
                _largeSegmentStorageRoot = LocalLargeSegmentStorageRoot.open(Paths.get(_largeSegmentStoragePath));
            } catch (RuntimeException e) {
                _log.warn("Large-segment local storage is disabled because the storage path is invalid", e);
            }
            return _largeSegmentStorageRoot;
        }
    }

    private void closeLocalStorageRoot() {
        if (_largeSegmentStorage instanceof AutoCloseable) {
            try {
                ((AutoCloseable) _largeSegmentStorage).close();
            } catch (Exception e) {
                _log.warn("Unable to close large-segment storage", e);
            }
        }
        synchronized (_largeSegmentStorageRootLock) {
            _largeSegmentStorageRootClosed = true;
            if (_largeSegmentStorageRoot == null) {
                return;
            }
            _largeSegmentStorageRoot.close();
            _largeSegmentStorageRoot = null;
        }
    }

    @Override
    public boolean isDestroyed() {
        return isTerminated;
    }

    protected static SplitHttpClient buildSplitHttpClient(String apiToken, SplitClientConfig config,
            SDKMetadata sdkMetadata, RequestDecorator requestDecorator)
            throws URISyntaxException, IOException {
        return buildSplitHttpClient(apiToken, config, sdkMetadata, requestDecorator, buildSSLContext(config));
    }

    private static SplitHttpClient buildSplitHttpClient(String apiToken, SplitClientConfig config,
            SDKMetadata sdkMetadata, RequestDecorator requestDecorator, SSLContext sslContext)
            throws URISyntaxException, IOException {
        HttpClientBuilder httpClientbuilder = buildBaseHttpClient(config, config.readTimeout(), sslContext)
                .addRequestInterceptorLast(new GzipEncoderRequestInterceptor())
                .addResponseInterceptorLast((new GzipDecoderResponseInterceptor()));

        return SplitHttpClientImpl.create(httpClientbuilder.build(),
                requestDecorator,
                apiToken,
                sdkMetadata);
    }

    private static CloseableHttpClient buildLargeSegmentsHttpClient(SplitClientConfig config, SSLContext sslContext)
            throws IOException {
        return buildBaseHttpClient(config, config.readTimeout(), sslContext)
                .disableContentCompression()
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build();
    }

    private static HttpClientBuilder buildBaseHttpClient(SplitClientConfig config, long readTimeout,
                                                          SSLContext sslContext) throws IOException {
        SSLConnectionSocketFactory sslSocketFactory = SSLConnectionSocketFactoryBuilder.create()
                .setSslContext(sslContext)
                .setTlsVersions(TLS.V_1_1, TLS.V_1_2)
                .build();
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(config.connectionTimeout()))
                .setCookieSpec(StandardCookieSpec.STRICT)
                .build();
        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setSSLSocketFactory(sslSocketFactory)
                .setDefaultSocketConfig(SocketConfig.custom()
                        .setSoTimeout(Timeout.ofMilliseconds(readTimeout))
                        .build())
                .setValidateAfterInactivity(TimeValue.ofMilliseconds(config.validateAfterInactivityInMillis()))
                .build();
        cm.setMaxTotal(20);
        cm.setDefaultMaxPerRoute(20);
        HttpClientBuilder httpClientbuilder = HttpClients.custom()
                .setConnectionManager(cm)
                .setDefaultRequestConfig(requestConfig);
        if (config.proxy() != null || config.proxyConfiguration() != null) {
            httpClientbuilder = setupProxy(httpClientbuilder, config);
        }
        return httpClientbuilder;
    }

    private static CloseableHttpClient buildSSEdHttpClient(String apiToken, SplitClientConfig config,
            SDKMetadata sdkMetadata) throws IOException {
        return buildSSEdHttpClient(apiToken, config, sdkMetadata, buildSSLContext(config));
    }

    private static CloseableHttpClient buildSSEdHttpClient(String apiToken, SplitClientConfig config,
            SDKMetadata sdkMetadata, SSLContext sslContext) throws IOException {
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(SSE_CONNECT_TIMEOUT))
                .build();

        SSLConnectionSocketFactory sslSocketFactory = SSLConnectionSocketFactoryBuilder.create()
                .setSslContext(sslContext)
                .setTlsVersions(TLS.V_1_1, TLS.V_1_2)
                .build();

        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setSSLSocketFactory(sslSocketFactory)
                .setDefaultSocketConfig(SocketConfig.custom()
                        .setSoTimeout(Timeout.ofMilliseconds(SSE_SOCKET_TIMEOUT))
                        .build())
                .build();
        cm.setMaxTotal(1);
        cm.setDefaultMaxPerRoute(1);

        HttpClientBuilder httpClientbuilder = HttpClients.custom()
                .setConnectionManager(cm)
                .setDefaultRequestConfig(requestConfig)
                .addRequestInterceptorLast(SdkMetadataInterceptorFilter.instance(sdkMetadata))
                .addRequestInterceptorLast(ClientKeyInterceptorFilter.instance(apiToken));

        // Set up proxy is it exists
        if (config.proxy() != null || config.proxyConfiguration() != null) {
            httpClientbuilder = setupProxy(httpClientbuilder, config);
        }

        return httpClientbuilder.build();
    }

    private static SSLContext buildSSLContext(SplitClientConfig config) throws IOException, NullPointerException {
        SSLContext sslContext;
        if (config.proxyConfiguration() != null && config.proxyConfiguration().getP12File() != null) {
            _log.debug("Proxy setup using mTLS");
            InputStream keystoreStream = null;
            try {
                KeyStore keyStore = KeyStore.getInstance("PKCS12");
                keystoreStream = config.proxyConfiguration().getP12File();
                keyStore.load(keystoreStream, config.proxyConfiguration().getPassKey().toCharArray());
                sslContext = SSLContexts.custom()
                        .loadKeyMaterial(keyStore, config.proxyConfiguration().getPassKey().toCharArray())
                        .build();
            } catch (Exception e) {
                _log.error("Exception caught while processing p12 file for Proxy mTLS auth: ", e);
                _log.warn("Ignoring p12 mTLS config and switching to default context");
                sslContext = SSLContexts.createSystemDefault();
            } finally {
                if (keystoreStream != null) {
                    keystoreStream.close();
                }
            }
        } else {
            sslContext = SSLContexts.createSystemDefault();
        }
        return sslContext;
    }

    private static HttpClientBuilder setupProxy(HttpClientBuilder httpClientbuilder, SplitClientConfig config) {
        _log.info("Initializing Split SDK with proxy settings");
        if (config.proxyConfiguration() != null) {
            return useProxyConfiguration(httpClientbuilder, config);
        } else {
            return useLegacyProxyConfiguration(httpClientbuilder, config);
        }
    }

    private static HttpClientBuilder useLegacyProxyConfiguration(HttpClientBuilder httpClientbuilder, SplitClientConfig config) {
        HttpHost proxyHost = config.proxy();
        addProxyHost(httpClientbuilder, proxyHost);
        if (config.proxyUsername() != null && config.proxyPassword() != null) {
            return addProxyBasicAuth(httpClientbuilder, proxyHost, config.proxyUsername(), config.proxyPassword());
        }
        
        return httpClientbuilder;
    }

    private static HttpClientBuilder useProxyConfiguration(HttpClientBuilder httpClientbuilder, SplitClientConfig config) {
        HttpHost proxyHost = config.proxyConfiguration().getHost();
        addProxyHost(httpClientbuilder, proxyHost);
        if (config.proxyConfiguration().getProxyCredentialsProvider() == null) {
            return httpClientbuilder;
        }

        if (config.proxyConfiguration().getProxyCredentialsProvider() instanceof io.split.client.dtos.BasicCredentialsProvider) {
            io.split.client.dtos.BasicCredentialsProvider basicAuth =
                    (io.split.client.dtos.BasicCredentialsProvider) config.proxyConfiguration().getProxyCredentialsProvider();
            return addProxyBasicAuth(httpClientbuilder, proxyHost, basicAuth.getUsername(), basicAuth.getPassword());
        }

        _log.debug("Proxy setup using Bearer token");
        httpClientbuilder.setDefaultCredentialsProvider(new HttpClientDynamicCredentials(
                    (BearerCredentialsProvider) config.proxyConfiguration().getProxyCredentialsProvider()));
        return httpClientbuilder;
    }

    private static void addProxyHost(HttpClientBuilder httpClientbuilder, HttpHost proxyHost) {
        DefaultProxyRoutePlanner routePlanner = new DefaultProxyRoutePlanner(proxyHost);
        httpClientbuilder.setRoutePlanner(routePlanner);
    }

    private static HttpClientBuilder addProxyBasicAuth(HttpClientBuilder httpClientbuilder, HttpHost proxyHost, String userName, String password) {
        _log.debug("Proxy setup using Basic authentication");
        BasicCredentialsProvider credsProvider = new BasicCredentialsProvider();
        AuthScope siteScope = new AuthScope(proxyHost.getHostName(), proxyHost.getPort());
        Credentials siteCreds = new UsernamePasswordCredentials(userName,
                password.toCharArray());
        credsProvider.setCredentials(siteScope, siteCreds);
        httpClientbuilder.setDefaultCredentialsProvider(credsProvider);
        return httpClientbuilder;
    }

    private SegmentSynchronizationTaskImp buildSegments(SplitClientConfig config,
            SegmentCacheProducer segmentCacheProducer,
            SplitCacheConsumer splitCacheConsumer, RuleBasedSegmentCacheConsumer ruleBasedSegmentCache,
            SdkEventsNotifier notifier) throws URISyntaxException {
        SegmentChangeFetcher segmentChangeFetcher = HttpSegmentChangeFetcher.create(_splitHttpClient, _rootTarget,
                _telemetryStorageProducer);

        return new SegmentSynchronizationTaskImp(segmentChangeFetcher,
                config.segmentsRefreshRate(),
                config.numThreadsForSegmentFetch(),
                segmentCacheProducer,
                _telemetryStorageProducer,
                splitCacheConsumer,
                config.getThreadFactory(),
                ruleBasedSegmentCache,
                notifier);
    }

    static final class LargeSegmentDefinitionReconciler implements Runnable {
        private final Consumer<Set<String>> _reconciler;
        private final SplitCacheProducer _splitCache;
        private final RuleBasedSegmentCacheConsumer _ruleBasedSegmentCache;
        private final Object _lock = new Object();

        LargeSegmentDefinitionReconciler(LargeSegmentSynchronizer synchronizer, SplitCacheProducer splitCache,
                                         RuleBasedSegmentCacheConsumer ruleBasedSegmentCache) {
            this(synchronizer::onDefinitionsChanged, splitCache, ruleBasedSegmentCache);
        }

        LargeSegmentDefinitionReconciler(Consumer<Set<String>> reconciler, SplitCacheProducer splitCache,
                                         RuleBasedSegmentCacheConsumer ruleBasedSegmentCache) {
            _reconciler = reconciler;
            _splitCache = splitCache;
            _ruleBasedSegmentCache = ruleBasedSegmentCache;
        }

        /** Collects and reconciles the latest large-segment references in callback order. */
        @Override
        public void run() {
            synchronized (_lock) {
                Set<String> references = new HashSet<>(_splitCache.getLargeSegments());
                references.addAll(_ruleBasedSegmentCache.getLargeSegments());
                _reconciler.accept(references);
            }
        }
    }

    private SplitFetcher buildSplitFetcher(SplitCacheProducer splitCacheProducer, SplitParser splitParser,
            FlagSetsFilter flagSetsFilter, RuleBasedSegmentParser ruleBasedSegmentParser,
           RuleBasedSegmentCacheProducer ruleBasedSegmentCache, boolean isRootURIOverriden,
           SdkEventsNotifier notifier, Runnable definitionsChangedListener) throws URISyntaxException {
        SplitChangeFetcher splitChangeFetcher = HttpSplitChangeFetcher.create(_splitHttpClient, _rootTarget,
                _telemetryStorageProducer, isRootURIOverriden);
        return new SplitFetcherImp(splitChangeFetcher, splitParser, splitCacheProducer, _telemetryStorageProducer,
                flagSetsFilter, ruleBasedSegmentParser, ruleBasedSegmentCache, notifier, definitionsChangedListener);
    }

    private ImpressionsManagerImpl buildImpressionsManager(SplitClientConfig config,
            ImpressionsStorageConsumer impressionsStorageConsumer,
            ImpressionsStorageProducer impressionsStorageProducer) throws URISyntaxException {
        List<ImpressionListener> impressionListeners = new ArrayList<>();
        if (config.integrationsConfig() != null) {
            config.integrationsConfig().getImpressionsListeners(IntegrationsConfig.Execution.ASYNC).stream()
                    .map(l -> AsynchronousImpressionListener.build(l.listener(), l.queueSize()))
                    .collect(Collectors.toCollection(() -> impressionListeners));

            config.integrationsConfig().getImpressionsListeners(IntegrationsConfig.Execution.SYNC).stream()
                    .map(IntegrationsConfig.ImpressionListenerWithMeta::listener)
                    .collect(Collectors.toCollection(() -> impressionListeners));
        }
        ProcessImpressionStrategy processImpressionStrategy = null;
        ImpressionCounter counter = new ImpressionCounter();
        ImpressionListener listener = !impressionListeners.isEmpty()
                ? new ImpressionListener.FederatedImpressionListener(impressionListeners)
                : null;
        ProcessImpressionNone processImpressionNone = new ProcessImpressionNone(listener != null, _uniqueKeysTracker, counter);

        switch (config.impressionsMode()) {
            case OPTIMIZED:
                ImpressionObserver impressionObserver = new ImpressionObserver(config.getLastSeenCacheSize());
                processImpressionStrategy = new ProcessImpressionOptimized(listener != null, impressionObserver,
                        counter, _telemetryStorageProducer);
                break;
            case DEBUG:
                impressionObserver = new ImpressionObserver(config.getLastSeenCacheSize());
                processImpressionStrategy = new ProcessImpressionDebug(listener != null, impressionObserver);
                break;
            case NONE:
                processImpressionStrategy = processImpressionNone;
                break;
        }
        return ImpressionsManagerImpl.instance(config, _telemetryStorageProducer, impressionsStorageConsumer,
                impressionsStorageProducer,
                _impressionsSender, processImpressionNone, processImpressionStrategy, counter, listener);
    }

    private SDKMetadata createSdkMetadata(boolean ipAddressEnabled, String splitSdkVersion) {
        String machineName = "";
        String ip = "";

        if (ipAddressEnabled) {
            try {
                InetAddress localHost = InetAddress.getLocalHost();
                machineName = localHost.getHostName();
                ip = localHost.getHostAddress();
            } catch (Exception e) {
                _log.error("Could not resolve InetAddress", e);
            }
        }
        return new SDKMetadata(splitSdkVersion, ip, machineName);
    }

    private void manageSdkReady(SplitClientConfig config) {
        ExecutorService executorService = buildExecutorService(config.getThreadFactory(),
                "SPLIT-SDKReadyForConsumer-%d");
        executorService.submit(() -> {
            while (!_userStorageWrapper.connect()) {
                try {
                    Thread.currentThread().sleep(1000);
                } catch (InterruptedException e) {
                    _log.warn("Sdk Initializer thread interrupted");
                    Thread.currentThread().interrupt();
                }
            }
            _gates.sdkInternalReady();
            _eventsManager.notifyInternalEvent(SdkInternalEvent.SDK_READY, SdkEventMetadata.ready(false, null));
            _telemetrySynchronizer.synchronizeConfig(config, System.currentTimeMillis(),
                    ApiKeyCounter.getApiKeyCounterInstance().getFactoryInstances(), new ArrayList<>());
        });
    }

    private UniqueKeysTracker createUniqueKeysTracker(SplitClientConfig config) {
        int uniqueKeysRefreshRate = config.operationMode().equals(OperationMode.STANDALONE)
                ? config.uniqueKeysRefreshRateInMemory()
                : config.uniqueKeysRefreshRateRedis();
        return new UniqueKeysTrackerImp(_telemetrySynchronizer, uniqueKeysRefreshRate,
                config.filterUniqueKeysRefreshRate(),
                config.getThreadFactory());
    }

    private SplitChangeFetcher createSplitChangeFetcher(SplitClientConfig splitClientConfig) {
        String splitFile = splitClientConfig.splitFile();
        InputStream inputStream = splitClientConfig.inputStream();
        FileTypeEnum fileType = splitClientConfig.fileType();
        InputStreamProvider inputStreamProvider;
        if (splitFile != null || !isInputStreamConfigValid(inputStream, fileType)) {
            if (splitFile == null) {
                _log.warn("The InputStream config is invalid");
            }
            fileType = getFileTypeFromFileName(splitFile);
            inputStreamProvider = new FileInputStreamProvider(splitFile);
        } else {
            inputStreamProvider = new StaticContentInputStreamProvider(inputStream);
        }
        try {
            switch (fileType) {
                case JSON:
                    return new JsonLocalhostSplitChangeFetcher(inputStreamProvider);
                case YAML:
                case YML:
                    return new YamlLocalhostSplitChangeFetcher(inputStreamProvider);
                default:
                    _log.warn(LEGACY_LOG_MESSAGE);
                    return new LegacyLocalhostSplitChangeFetcher(splitFile);
            }
        } catch (Exception e) {
            _log.warn(String.format("There was no file named %s found. " +
                    "We created a split client that returns default treatments for all feature flags for all of your users. "
                    +
                    "If you wish to return a specific treatment for a feature flag, enter the name of that feature flag name and "
                    +
                    "treatment name separated by whitespace in %s; one pair per line. Empty lines or lines starting with '#' are "
                    +
                    "considered comments",
                    splitFile, splitFile), e);
        }
        _log.warn(LEGACY_LOG_MESSAGE);
        return new LegacyLocalhostSplitChangeFetcher(splitFile);
    }

    private Boolean isInputStreamConfigValid(InputStream inputStream, FileTypeEnum fileType) {
        return inputStream != null && fileType != null;
    }

    private FileTypeEnum getFileTypeFromFileName(String fileName) {
        try {
            return FileTypeEnum.valueOf(Files.getFileExtension(fileName).toUpperCase());
        } catch (Exception e) {
            return FileTypeEnum.LEGACY;
        }

    }
}
