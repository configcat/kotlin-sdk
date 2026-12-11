package com.configcat

import com.configcat.fetch.ConfigFetcher
import com.configcat.fetch.RefreshErrorCode
import com.configcat.fetch.RefreshResult
import com.configcat.log.ConfigCatLogMessages
import com.configcat.log.DefaultLogger
import com.configcat.log.InternalLogger
import com.configcat.log.LogLevel
import com.configcat.log.Logger
import com.configcat.model.SettingType
import com.configcat.override.FlagOverrides
import com.configcat.override.OverrideBehavior
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.ProxyConfig
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Configuration options for [ConfigCatClient].
 */
public class ConfigCatOptions {
    /**
     * Default: 30s. The maximum wait time for an HTTP response.
     */
    public var requestTimeout: Duration = 30.seconds

    /**
     * The base ConfigCat CDN url.
     */
    public var baseUrl: String? = null

    /**
     * The internal logger implementation. The default logger writes the messages with [println].
     */
    public var logger: Logger = DefaultLogger()

    /**
     * Default: [LogLevel.WARNING]. The internal log level.
     */
    public var logLevel: LogLevel = LogLevel.WARNING

    /**
     * The cache implementation used to cache the downloaded configurations.
     */
    public var configCache: ConfigCache? = defaultCache()

    /**
     * Default: [DataGovernance.GLOBAL]. Set this parameter to be in sync with the
     * Data Governance preference on the [Dashboard](https://app.configcat.com/organization/data-governance).
     * (Only Organization Admins have access)
     */
    public var dataGovernance: DataGovernance = DataGovernance.GLOBAL

    /**
     * The polling mode.
     */
    public var pollingMode: PollingMode = autoPoll()

    /**
     * Feature flag and setting overrides.
     */
    public var flagOverrides: (FlagOverrides.() -> Unit)? = null

    /**
     * The underlying Ktor HTTP engine used to fetch the latest configuration.
     */
    public var httpEngine: HttpClientEngine? = null

    /**
     * Proxy configuration for the HTTP engine.
     */
    public var httpProxy: ProxyConfig? = null

    /**
     * The default user, used as fallback when there's no user
     * parameter is passed to the [ConfigCatClient.getValue] method.
     */
    public var defaultUser: ConfigCatUser? = null

    /**
     * Indicates whether the SDK should be initialized in offline mode or not.
     */
    public var offline: Boolean = false

    /**
     * Hooks for events fired by [ConfigCatClient].
     */
    public var hooks: Hooks = Hooks()

    /**
     * Represents an optional monitor for tracking application state changes within the SDK.
     *
     * Allows detection of changes to determine if the SDK is allowed to perform operations such as HTTP calls.
     * Typically used to manage the SDK's behavior in response to application lifecycle events (e.g., going
     * online or offline).
     *
     * The `StateMonitor` implementation can be subscribed to monitor real-time state updates or
     * queried to check if the SDK is currently permitted to use HTTP.
     * If set to `null`, state monitoring will not be active.
     */
    public var stateMonitor: StateMonitor? = null

    internal var sdkKey: String? = null

    internal fun isBaseURLCustom(): Boolean = !baseUrl.isNullOrEmpty()
}

/**
 * ConfigCat SDK client.
 * Coroutine cancellation is propagated rather than converted to evaluation or refresh failures.
 */
public interface ConfigCatClient {
    /**
     * Gets the value of a feature flag or setting as [Any] identified by the given [key].
     *
     * @param key          the identifier of the feature flag or setting.
     * @param defaultValue in case of any failure, this value will be returned.
     * @param user         the user object.
     */
    public suspend fun getAnyValue(
        key: String,
        defaultValue: Any?,
        user: ConfigCatUser?,
    ): Any?

    /**
     * Gets the value and evaluation details of a feature flag or setting identified by the given [key].
     *
     * @param key          the identifier of the feature flag or setting.
     * @param defaultValue in case of any failure, this value will be returned.
     * @param user         the user object.
     */
    public suspend fun getAnyValueDetails(
        key: String,
        defaultValue: Any?,
        user: ConfigCatUser?,
    ): EvaluationDetails

    /**
     * Gets the values along with evaluation details of all feature flags and settings.
     *
     * @param user the user object.
     */
    public suspend fun getAllValueDetails(user: ConfigCatUser? = null): Collection<EvaluationDetails>

    /**
     * Gets the key of a setting and its value identified by the given [variationId] (analytics).
     *
     * @param variationId the Variation ID.
     */
    public suspend fun getKeyAndValue(variationId: String): Pair<String, Any>?

    /**
     * Gets a collection of all setting keys.
     */
    public suspend fun getAllKeys(): Collection<String>

    /**
     * Gets the values of all feature flags or settings. The [user] param identifies the caller.
     *
     * @param user the user object.
     */
    public suspend fun getAllValues(user: ConfigCatUser? = null): Map<String, Any?>

    /**
     * Updates the internally cached config by synchronizing with the external cache (if any),
     * then by fetching the latest version from the ConfigCat CDN (provided that the client is online).
     * If the client is closed, no synchronization or HTTP requests are performed.
     */
    public suspend fun forceRefresh(): RefreshResult

    /**
     * Configures the SDK to not initiate HTTP requests and work only from its cache.
     */
    public fun setOnline()

    /**
     * Set the client to offline mode. HTTP calls are not allowed.
     */
    public fun setOffline()

    /**
     * True when the SDK is configured not to initiate HTTP requests, otherwise false.
     */
    public val isOffline: Boolean

    /**
     * Gets the [Hooks] object for subscribing events.
     */
    public val hooks: Hooks

    /**
     * Sets the default user.
     * If no user specified in the following calls [getValue], [getAnyValue], [getAllValues], [getValueDetails],
     * [getAnyValueDetails], [getAllValueDetails] the default user value will be used.
     *
     * @param user The new default user.
     */
    public fun setDefaultUser(user: ConfigCatUser)

    /**
     * Sets the default user to null.
     */
    public fun clearDefaultUser()

    /**
     * Closes the client.
     * Evaluation remains available using the last internally cached config data, or returns
     * default values if no config data is available. Further refresh operations do not update the config.
     */
    public fun close()

    /**
     * Get the client closed status.
     */
    public fun isClosed(): Boolean

    /**
     * Waits for the client to reach the ready state, i.e. to complete initialization.
     *
     * Ready state is reached as soon as the initial sync with the external cache (if any) completes.
     * If this does not produce up-to-date config data, and the client is online (i.e. HTTP requests are allowed),
     * the first config fetch operation is also awaited in Auto Polling mode before ready state is reported.
     *
     * That is, reaching the ready state usually means the client is ready to evaluate feature flags and settings.
     * However, please note that this is not guaranteed. In case of initialization failure or timeout,
     * the internal cache may be empty or expired even after the ready state is reported. You can verify this by
     * checking the return value.
     *
     * @return the state of the internal cache at the time the initialization was completed.
     */
    public suspend fun waitForReady(): ClientCacheState

    /**
     * Captures the SDK's internally cached config data.
     * It does not attempt to update it by synchronizing with the external cache or by fetching
     * the latest version from the ConfigCat CDN.
     *
     * Therefore, it is recommended to use snapshots in conjunction with the Auto Polling mode,
     * where the SDK automatically updates the internal cache in the background.
     *
     * For other polling modes, you will need to manually initiate a cache
     * update by invoking [ConfigCatClient.forceRefresh].
     *
     * @return the captured snapshot.
     */
    public fun snapshot(): ConfigCatClientSnapshot

    /**
     * Companion object of [ConfigCatClient].
     */
    public companion object {
        /**
         * Closes all [ConfigCatClient] instances.
         */
        public fun closeAll(): Unit = Client.closeAll()
    }
}

/**
 * Creates a new or gets an already existing [ConfigCatClient] for the given [sdkKey].
 *
 * This method accepts an optional functional parameter to configure the constructed [ConfigCatClient].
 *
 * ```
 * val client = ConfigCatClient("YOUR-SDK-KEY") {
 *     pollingMode = autoPoll()
 * }
 * ```
 */
public fun ConfigCatClient(
    sdkKey: String,
    block: ConfigCatOptions.() -> Unit = {},
): ConfigCatClient = Client.get(sdkKey, ConfigCatOptions().apply(block))

/**
 * Creates a new or gets an already existing [ConfigCatClient] for the given [sdkKey].
 *
 * This method accepts an optional [ConfigCatOptions] parameter to configure the constructed [ConfigCatClient].
 *
 * ```
 * val options = ConfigCatOptions()
 * options.pollingMode = autoPoll()
 *
 * val client = ConfigCatClient("YOUR-SDK-KEY", options)
 * ```
 */
public fun ConfigCatClient(
    sdkKey: String,
    options: ConfigCatOptions,
): ConfigCatClient = Client.get(sdkKey, options)

/**
 * Gets the value of a feature flag or setting as [T] identified by the given [key].
 *
 * @param key          the identifier of the feature flag or setting.
 * @param defaultValue in case of any failure, this value will be returned.
 * @param user         the user object.
 * @param T            the type of the desired feature flag or setting. Only the following types are allowed: [String],
 * [Boolean], [Int] and [Double] (both nullable and non-nullable).
 */
public suspend inline fun <reified T> ConfigCatClient.getValue(
    key: String,
    defaultValue: T,
    user: ConfigCatUser? = null,
): T {
    require(
        T::class == Boolean::class ||
            T::class == String::class ||
            T::class == Int::class ||
            T::class == Double::class,
    ) {
        "Only the following types are supported: String, Boolean, Int, Double (both nullable and non-nullable)."
    }

    return getValueInternal(this, key, defaultValue, user, T::class) as T
}

@PublishedApi
internal suspend fun getValueInternal(
    configCatClient: ConfigCatClient,
    key: String,
    defaultValue: Any?,
    user: ConfigCatUser?,
    expectedType: KClass<*>,
): Any? =
    if (configCatClient is Client) {
        configCatClient.eval(key, defaultValue, user, allowAnyReturnType = false, expectedType = expectedType)
    } else {
        configCatClient.getAnyValue(key, defaultValue, user)
    }

/**
 * Gets the value and evaluation details of a feature flag or setting identified by the given [key].
 *
 * @param key          the identifier of the feature flag or setting.
 * @param defaultValue in case of any failure, this value will be returned.
 * @param user         the user object.
 * @param T            the type of the desired feature flag or setting. Only the following types are allowed: [String],
 * [Boolean], [Int] and [Double] (both nullable and non-nullable).
 */
public suspend inline fun <reified T> ConfigCatClient.getValueDetails(
    key: String,
    defaultValue: T,
    user: ConfigCatUser? = null,
): TypedEvaluationDetails<T> {
    require(
        T::class == Boolean::class ||
            T::class == String::class ||
            T::class == Int::class ||
            T::class == Double::class,
    ) {
        "Only the following types are supported: String, Boolean, Int, Double (both nullable and non-nullable)."
    }

    val details = getValueDetailsInternal(this, key, defaultValue, user, T::class)
    return TypedEvaluationDetails(
        details.key,
        details.variationId,
        details.user,
        details.isDefaultValue,
        details.error,
        details.errorCode,
        details.errorException,
        details.value as T,
        details.fetchTimeUnixMilliseconds,
        details.matchedTargetingRule,
        details.matchedPercentageOption,
    )
}

@PublishedApi
internal suspend fun getValueDetailsInternal(
    configCatClient: ConfigCatClient,
    key: String,
    defaultValue: Any?,
    user: ConfigCatUser?,
    expectedType: KClass<*>,
): EvaluationDetails =
    if (configCatClient is Client) {
        configCatClient.evalDetails(key, defaultValue, user, allowAnyReturnType = false, expectedType = expectedType)
    } else {
        configCatClient.getAnyValueDetails(key, defaultValue, user)
    }

internal class Client private constructor(
    private val sdkKey: String,
    options: ConfigCatOptions,
) : ConfigCatClient,
    Closeable {
    private val service: ConfigService?
    private val flagOverrides: FlagOverrides?
    private val evaluator: Evaluator
    private val flagEvaluator: FlagEvaluator
    private val logger: InternalLogger
    private val snapshotBuilder: SnapshotBuilder
    private val isClosed = AtomicBoolean(false)

    override val hooks: Hooks

    init {
        options.sdkKey = sdkKey
        logger = InternalLogger(options.logger, options.logLevel, options.hooks)
        hooks = options.hooks
        flagOverrides = options.flagOverrides?.let { FlagOverrides().apply(it) }
        evaluator = Evaluator(logger)
        flagEvaluator = FlagEvaluator(logger, evaluator, options.hooks)
        snapshotBuilder = SnapshotBuilder(flagEvaluator, flagOverrides, logger, options.defaultUser)
        service =
            if (flagOverrides != null && flagOverrides.behavior == OverrideBehavior.LOCAL_ONLY) {
                hooks.invokeOnClientReady(
                    snapshotBuilder,
                    InMemoryResult(
                        SettingResult.empty,
                        ClientCacheState.HAS_LOCAL_OVERRIDE_FLAG_DATA_ONLY,
                    ),
                )
                null
            } else {
                ConfigService(options, snapshotBuilder, ConfigFetcher(options, logger), logger, options.hooks)
            }
    }

    internal suspend fun eval(
        key: String,
        defaultValue: Any?,
        user: ConfigCatUser?,
        allowAnyReturnType: Boolean,
        expectedType: KClass<*>? = null,
    ): Any? {
        require(key.isNotEmpty()) { "'key' cannot be empty." }

        val settingResult = getSettings()
        val evalUser = user ?: snapshotBuilder.defaultUser.load()
        return flagEvaluator.findAndEvalFlag(
            settingResult,
            key,
            defaultValue,
            evalUser,
            "getValue",
            allowAnyReturnType,
            expectedType,
        )
    }

    override suspend fun getAnyValue(
        key: String,
        defaultValue: Any?,
        user: ConfigCatUser?,
    ): Any? = eval(key, defaultValue, user, allowAnyReturnType = true)

    internal suspend fun evalDetails(
        key: String,
        defaultValue: Any?,
        user: ConfigCatUser?,
        allowAnyReturnType: Boolean,
        expectedType: KClass<*>? = null,
    ): EvaluationDetails {
        require(key.isNotEmpty()) { "'key' cannot be empty." }

        val settingResult = getSettings()
        val evalUser = user ?: snapshotBuilder.defaultUser.load()

        return flagEvaluator.findAndEvalFlagDetails(
            settingResult,
            key,
            defaultValue,
            evalUser,
            "getValueDetails",
            allowAnyReturnType,
            expectedType,
        )
    }

    override suspend fun getAnyValueDetails(
        key: String,
        defaultValue: Any?,
        user: ConfigCatUser?,
    ): EvaluationDetails = evalDetails(key, defaultValue, user, allowAnyReturnType = true)

    override suspend fun getAllValueDetails(user: ConfigCatUser?): Collection<EvaluationDetails> {
        val settingResult = getSettings()
        if (!checkSettingsAvailable(settingResult, "empty list")) {
            return emptyList()
        }
        return try {
            settingResult.settings.map {
                flagEvaluator.evalFlag(
                    it.value,
                    it.key,
                    user ?: snapshotBuilder.defaultUser.load(),
                    settingResult.fetchTime,
                    settingResult.settings,
                )
            }
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            val errorMessage =
                ConfigCatLogMessages.getSettingEvaluationErrorWithEmptyValue("getAllValueDetails", "empty list")
            logger.error(1002, errorMessage, exception)
            emptyList()
        }
    }

    override suspend fun getKeyAndValue(variationId: String): Pair<String, Any>? {
        require(variationId.isNotEmpty()) { "'variationId' cannot be empty." }

        try {
            val settingResult = getSettings()
            if (!checkSettingsAvailable(settingResult, "null")) {
                return null
            }
            val settings = settingResult.settings
            for ((key, value) in settings) {
                if (value.variationId == variationId) {
                    return Pair(
                        key,
                        value.settingValue.validateType(value.type),
                    )
                }
                value.targetingRules?.forEach { targetingRule ->
                    if (targetingRule.servedValue != null) {
                        if (targetingRule.servedValue.variationId == variationId) {
                            return Pair(
                                key,
                                targetingRule.servedValue.value.validateType(value.type),
                            )
                        }
                    } else if (!targetingRule.percentageOptions.isNullOrEmpty()) {
                        targetingRule.percentageOptions.forEach { percentageOption ->
                            if (percentageOption.variationId == variationId) {
                                return Pair(
                                    key,
                                    percentageOption.value.validateType(value.type),
                                )
                            }
                        }
                    } else {
                        throw InvalidConfigModelException("Targeting rule THEN part is missing or invalid.")
                    }
                }
                value.percentageOptions?.forEach { percentageOption ->
                    if (percentageOption.variationId == variationId) {
                        return Pair(
                            key,
                            percentageOption.value.validateType(value.type),
                        )
                    }
                }
            }
            this.logger.error(2011, ConfigCatLogMessages.getSettingForVariationIdIsNotPresent(variationId))
            return null
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            val errorMessage = ConfigCatLogMessages.getSettingEvaluationErrorWithEmptyValue("getKeyAndValue", "null")
            logger.error(1002, errorMessage, exception)
            return null
        }
    }

    override suspend fun getAllKeys(): Collection<String> {
        val settingResult = getSettings()
        if (!checkSettingsAvailable(settingResult, "empty array")) {
            return emptyList()
        }
        return settingResult.settings.keys
    }

    override suspend fun getAllValues(user: ConfigCatUser?): Map<String, Any?> {
        val settingResult = getSettings()
        if (!checkSettingsAvailable(settingResult, "empty map")) {
            return emptyMap()
        }
        return try {
            return settingResult.settings
                .map {
                    val evaluated =
                        flagEvaluator.evalFlag(
                            it.value,
                            it.key,
                            user ?: snapshotBuilder.defaultUser.load(),
                            settingResult.fetchTime,
                            settingResult.settings,
                        )
                    it.key to evaluated.value
                }.toMap()
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            val errorMessage = ConfigCatLogMessages.getSettingEvaluationErrorWithEmptyValue("getAllValues", "empty map")
            logger.error(1002, errorMessage, exception)
            emptyMap()
        }
    }

    override suspend fun forceRefresh(): RefreshResult =
        service?.refresh() ?: RefreshResult(
            false,
            "Client is configured to use the LOCAL_ONLY override behavior, which prevents " +
                "synchronization with external cache and making HTTP requests.",
            RefreshErrorCode.LOCAL_ONLY_CLIENT,
            null,
        )

    override fun setOffline() {
        if (service == null || isClosed()) {
            this.logger.warning(
                3201,
                ConfigCatLogMessages.getConfigServiceMethodHasNoEffectDueToClosedClient("setOffline"),
            )
            return
        }
        service.offline()
    }

    override fun setOnline() {
        if (service == null || isClosed()) {
            this.logger.warning(
                3201,
                ConfigCatLogMessages.getConfigServiceMethodHasNoEffectDueToClosedClient("setOnline"),
            )
            return
        }
        service.online()
    }

    override val isOffline: Boolean
        get() = service?.isOffline ?: true

    override fun setDefaultUser(user: ConfigCatUser) {
        snapshotBuilder.defaultUser.store(user)
    }

    override fun clearDefaultUser() {
        snapshotBuilder.defaultUser.store(null)
    }

    override fun close() {
        lock.withLock {
            if (instances[sdkKey] == this) {
                instances.remove(sdkKey)
            }
        }
        closeResources()
    }

    override fun isClosed(): Boolean = isClosed.load()

    override suspend fun waitForReady(): ClientCacheState {
        if (flagOverrides != null && flagOverrides.behavior == OverrideBehavior.LOCAL_ONLY) {
            return ClientCacheState.HAS_LOCAL_OVERRIDE_FLAG_DATA_ONLY
        }
        return service?.waitForReady() ?: ClientCacheState.NO_FLAG_DATA
    }

    override fun snapshot(): ConfigCatClientSnapshot {
        val result = getInMemorySettings()
        return Snapshot(
            flagEvaluator,
            result.settingResult,
            result.cacheState,
            snapshotBuilder.defaultUser.load(),
            logger,
        )
    }

    private fun closeResources() {
        if (!this.isClosed.compareAndSet(expectedValue = false, newValue = true)) {
            return
        }
        service?.close()
        hooks.clear()
    }

    private suspend fun getSettings(): SettingResult {
        if (flagOverrides != null) {
            return when (flagOverrides.behavior) {
                OverrideBehavior.LOCAL_ONLY ->
                    SettingResult(
                        flagOverrides.dataSource.getOverrides(),
                        Instant.DISTANT_PAST,
                    )

                OverrideBehavior.LOCAL_OVER_REMOTE -> {
                    val result = service?.getSettings()
                    val remote = result?.settings ?: mapOf()
                    val local = flagOverrides.dataSource.getOverrides()
                    SettingResult(
                        remote + local,
                        result?.fetchTime ?: Instant.DISTANT_PAST,
                        isAvailable = result?.isAvailable == true || local.isNotEmpty(),
                    )
                }

                OverrideBehavior.REMOTE_OVER_LOCAL -> {
                    val result = service?.getSettings()
                    val remote = result?.settings ?: mapOf()
                    val local = flagOverrides.dataSource.getOverrides()
                    SettingResult(
                        local + remote,
                        result?.fetchTime ?: Instant.DISTANT_PAST,
                        isAvailable = result?.isAvailable == true || local.isNotEmpty(),
                    )
                }
            }
        }

        return service?.getSettings() ?: SettingResult.empty
    }

    private fun getInMemorySettings(): InMemoryResult {
        if (flagOverrides != null) {
            return when (flagOverrides.behavior) {
                OverrideBehavior.LOCAL_ONLY ->
                    InMemoryResult(
                        SettingResult(
                            flagOverrides.dataSource.getOverrides(),
                            Instant.DISTANT_PAST,
                        ),
                        ClientCacheState.HAS_LOCAL_OVERRIDE_FLAG_DATA_ONLY,
                    )

                OverrideBehavior.LOCAL_OVER_REMOTE -> {
                    val result = service?.getInMemoryState()
                    val remote = result?.settingResult?.settings ?: mapOf()
                    val local = flagOverrides.dataSource.getOverrides()
                    InMemoryResult(
                        SettingResult(
                            remote + local,
                            result?.settingResult?.fetchTime ?: Instant.DISTANT_PAST,
                            isAvailable = result?.settingResult?.isAvailable == true || local.isNotEmpty(),
                        ),
                        result?.cacheState ?: ClientCacheState.HAS_LOCAL_OVERRIDE_FLAG_DATA_ONLY,
                    )
                }

                OverrideBehavior.REMOTE_OVER_LOCAL -> {
                    val result = service?.getInMemoryState()
                    val remote = result?.settingResult?.settings ?: mapOf()
                    val local = flagOverrides.dataSource.getOverrides()
                    InMemoryResult(
                        SettingResult(
                            local + remote,
                            result?.settingResult?.fetchTime ?: Instant.DISTANT_PAST,
                            isAvailable = result?.settingResult?.isAvailable == true || local.isNotEmpty(),
                        ),
                        result?.cacheState ?: ClientCacheState.HAS_LOCAL_OVERRIDE_FLAG_DATA_ONLY,
                    )
                }
            }
        }

        return service?.getInMemoryState() ?: InMemoryResult(
            SettingResult.empty,
            ClientCacheState.NO_FLAG_DATA,
        )
    }

    private fun checkSettingsAvailable(
        settingResult: SettingResult,
        emptyResult: String,
    ): Boolean {
        if (settingResult.isEmpty()) {
            this.logger.error(1000, ConfigCatLogMessages.getConfigJsonIsNotPresentedWithEmptyResult(emptyResult))
            return false
        }
        return true
    }

    companion object {
        private val instances = mutableMapOf<String, Client>()
        private val lock = reentrantLock()

        fun get(
            sdkKey: String,
            options: ConfigCatOptions,
        ): Client {
            val flagOverrides = options.flagOverrides?.let { FlagOverrides().apply(it) }
            require(sdkKey.isNotEmpty()) { "SDK Key cannot be empty." }
            require(
                OverrideBehavior.LOCAL_ONLY == flagOverrides?.behavior ||
                    isValidKey(sdkKey, options.isBaseURLCustom()),
            ) {
                "SDK Key '$sdkKey' is invalid."
            }

            lock.withLock {
                val instance = instances[sdkKey]
                if (instance != null) {
                    instance.logger.warning(3000, ConfigCatLogMessages.getClientIsAlreadyCreated(sdkKey))
                    return instance
                }
                val client = Client(sdkKey, options)
                instances[sdkKey] = client
                return client
            }
        }

        private fun isValidKey(
            sdkKey: String,
            isCustomBaseURL: Boolean,
        ): Boolean {
            // configcat-proxy/ rules
            if (isCustomBaseURL &&
                sdkKey.length > Constants.SDK_KEY_PROXY_PREFIX.length &&
                sdkKey.startsWith(Constants.SDK_KEY_PROXY_PREFIX)
            ) {
                return true
            }
            val splitSDKKey = sdkKey.split("/").toTypedArray()
            // 22/22 rules
            return if (splitSDKKey.size == 2 &&
                splitSDKKey[0].length == Constants.SDK_KEY_SECTION_LENGTH &&
                splitSDKKey[1].length == Constants.SDK_KEY_SECTION_LENGTH
            ) {
                true
                // configcat-sdk-1/22/22 rules
            } else {
                splitSDKKey.size == 3 &&
                    splitSDKKey[0] == Constants.SDK_KEY_PREFIX &&
                    splitSDKKey[1].length == Constants.SDK_KEY_SECTION_LENGTH &&
                    splitSDKKey[2].length == Constants.SDK_KEY_SECTION_LENGTH
            }
        }

        fun removeFromInstances(client: Client) {
            lock.withLock {
                if (instances[client.sdkKey] == client) {
                    instances.remove(client.sdkKey)
                }
            }
        }

        fun closeAll() {
            val instancesToClose =
                lock.withLock {
                    val clients = instances.values.toList()
                    instances.clear()
                    clients
                }
            for (instance in instancesToClose) {
                instance.closeResources()
            }
        }
    }

    internal object SettingTypeHelper {
        fun Int.toSettingTypeOrNull(): SettingType? = SettingType.entries.firstOrNull { it.id == this }
    }
}
