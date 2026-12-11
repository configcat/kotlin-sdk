package com.configcat

import com.configcat.evaluation.EvaluationTestLogger
import com.configcat.evaluation.LogEvent
import com.configcat.fetch.RefreshErrorCode
import com.configcat.log.LogLevel
import com.configcat.override.OverrideBehavior
import com.configcat.override.OverrideDataSource
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.util.PlatformUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class ConfigCatClientTests {
    @AfterTest
    fun tearDown() {
        ConfigCatClient.closeAll()
    }

    @Test
    fun testNullableTypedEvaluationsValidateRequestedType() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content =
                            """
                            {"p":null,"f":{
                              "bool":{"t":0,"v":{"b":true}},
                              "string":{"t":1,"v":{"s":"text"}},
                              "int":{"t":2,"v":{"i":42}},
                              "double":{"t":3,"v":{"d":3.5}}
                            }}
                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                    )
                }
            val evaluations = mutableListOf<EvaluationDetails>()
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                    hooks.addOnFlagEvaluated { evaluations.add(it) }
                }
            assertTrue(client.forceRefresh().isSuccess)
            val snapshot = client.snapshot()

            for (key in listOf("bool", "string", "int", "double")) {
                assertNullableEvaluation<Boolean>(client, snapshot, evaluations, key, if (key == "bool") true else null)
                assertNullableEvaluation<String>(client, snapshot, evaluations, key, if (key == "string") "text" else null)
                assertNullableEvaluation<Int>(client, snapshot, evaluations, key, if (key == "int") 42 else null)
                assertNullableEvaluation<Double>(client, snapshot, evaluations, key, if (key == "double") 3.5 else null)
            }

            assertEquals(true, client.getAnyValue("bool", null, null))
            assertEquals(true, snapshot.getAnyValue("bool", null, null))
        }

    private suspend inline fun <reified T : Any> assertNullableEvaluation(
        client: ConfigCatClient,
        snapshot: ConfigCatClientSnapshot,
        evaluations: MutableList<EvaluationDetails>,
        key: String,
        expected: T?,
    ) {
        val expectedCode =
            if (expected == null) EvaluationErrorCode.SETTING_VALUE_TYPE_MISMATCH else EvaluationErrorCode.NONE
        val context = "$key as ${T::class}"

        evaluations.clear()
        assertEquals(expected, client.getValue<T?>(key, null), context)
        assertEquals(listOf(expectedCode), evaluations.map { it.errorCode }, context)
        evaluations.clear()
        val details = client.getValueDetails<T?>(key, null)
        assertEquals(expected, details.value, context)
        assertEquals(expectedCode, details.errorCode, context)
        assertEquals(expected == null, details.isDefaultValue, context)
        assertEquals(listOf(expectedCode), evaluations.map { it.errorCode }, context)

        evaluations.clear()
        assertEquals(expected, snapshot.getValue<T?>(key, null), context)
        assertEquals(listOf(expectedCode), evaluations.map { it.errorCode }, context)
        evaluations.clear()
        val snapshotDetails = snapshot.getValueDetails<T?>(key, null)
        assertEquals(expected, snapshotDetails.value, context)
        assertEquals(expectedCode, snapshotDetails.errorCode, context)
        assertEquals(expected == null, snapshotDetails.isDefaultValue, context)
        assertEquals(listOf(expectedCode), evaluations.map { it.errorCode }, context)
    }

    @Test
    fun testGetValue() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }
            val defs = mutableListOf<Deferred<Boolean>>()
            val iter = 1000

            backgroundScope.launch {
                repeat(iter) {
                    defs.add(async { client.getValue("fakeKey", false) })
                }
            }

            TestUtils.awaitUntil(5.seconds) {
                defs.size == iter
            }

            val results = awaitAll(*defs.toTypedArray())

            assertTrue { results.all { it } }
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testGetValueMissing() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val details = client.getValueDetails("non-existing", 0)
            assertEquals(0, details.value)
            assertEquals(EvaluationErrorCode.SETTING_KEY_MISSING, details.errorCode)
            assertTrue(details.isDefaultValue)
        }

    @Test
    fun testGetIntValue() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithInt(10),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(10, client.getValue("fakeKey", 0))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testGetIntValueFailed() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadGateway,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(0, client.getValue("fakeKey", 0))
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testGetValueTypeMismatch() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithString("fake"),
                        status = HttpStatusCode.OK,
                    )
                }

            val evaluationTestLogger = EvaluationTestLogger()

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    logLevel = LogLevel.ERROR
                    logger = evaluationTestLogger
                    configCache = SingleValueCache("")
                }

            val result = client.getValueDetails("fakeKey", 0)
            assertEquals(0, result.value)

            val errorLogs = mutableListOf<LogEvent>()

            val logsList = evaluationTestLogger.getLogList()
            for (i in logsList.indices) {
                val log = logsList[i]
                if (log.logLevel == LogLevel.ERROR) {
                    errorLogs.add(log)
                }
            }
            assertEquals(1, errorLogs.size, "Error size not matching")
            val errorMessage: String = errorLogs[0].logMessage
            assertContains(errorMessage, "[1002]")
            assertContains(
                errorMessage,
                "Error occurred in the `getValueDetails` method while evaluating setting 'fakeKey'. " +
                    "Returning the `defaultValue` parameter that you specified in your application: '0'.",
            )
            // we don't check the full exception message because the Integer class can be different in other platforms. We only check the first part of the message
            assertContains(
                errorMessage,
                "The type of a setting must match the type of the specified default value. Setting's " +
                    "type was {STRING} but the default value's type was ",
            )
            assertEquals(EvaluationErrorCode.SETTING_VALUE_TYPE_MISMATCH, result.errorCode)
            evaluationTestLogger.resetLogList()
        }

    @Test
    fun testGetValueInvalidJson() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "{",
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val details = client.getValueDetails("fakeKey", 0)
            assertEquals(0, details.value)
            assertEquals(EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE, details.errorCode)
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testGetIntValueBadRequest() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadRequest,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val details = client.getValueDetails("fakeKey", 0)
            assertEquals(0, details.value)
            assertEquals(EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE, details.errorCode)
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testGetStringValue() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithString("test"),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals("test", client.getValue("fakeKey", ""))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testGetStringValueFailed() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadGateway,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals("", client.getValue("fakeKey", ""))
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testGetDoubleValue() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithDouble(3.14),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(3.14, client.getValue("fakeKey", 0.0))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testGetDoubleValueFailed() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadGateway,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(0.0, client.getValue("fakeKey", 0.0))
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testGetBoolValue() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(true, client.getValue("fakeKey", false))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testGetBoolValueFailed() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadGateway,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(false, client.getValue("fakeKey", false))
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testRequestTimeout() =
        runTest {
            val mockEngine =
                MockEngine {
                    delay(3000)
                    respond(content = Data.formatJsonBodyWithBoolean(true), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    requestTimeout = 1.seconds
                }

            val ts = TimeSource.Monotonic
            val start = ts.markNow()
            assertEquals(false, client.getValue("fakeKey", false))
            val elapsed = ts.markNow() - start
            assertTrue(elapsed.inWholeSeconds in 1..2)
        }

    @Test
    fun testGetFromOnlyCache() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadRequest,
                    )
                }
            val sdkKey = TestUtils.randomSdkKey()
            val cacheKey: String =
                "${sdkKey}_${Constants.CONFIG_FILE_NAME}_${Constants.SERIALIZATION_FORMAT_VERSION}".encodeToByteArray()
                    .sha1Hex()
            val cache = InMemoryCache()
            cache.write(cacheKey, Data.formatCacheEntry("test"))
            val client =
                ConfigCatClient(sdkKey) {
                    httpEngine = mockEngine
                    configCache = cache
                    pollingMode =
                        autoPoll {
                            pollingInterval = 100.milliseconds
                        }
                }

            assertEquals("test", client.getValue("fakeKey", ""))

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 1
            }
        }

    @Test
    fun testOnlyCacheRefresh() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.NotFound,
                    )
                }
            val sdkKey = TestUtils.randomSdkKey()
            val cacheKey: String =
                "${sdkKey}_${Constants.CONFIG_FILE_NAME}_${Constants.SERIALIZATION_FORMAT_VERSION}".encodeToByteArray()
                    .sha1Hex()
            val cache = InMemoryCache()
            val opts = ConfigCatOptions()
            opts.configCache = cache
            opts.httpEngine = mockEngine
            cache.write(cacheKey, Data.formatCacheEntry("test"))
            val client = ConfigCatClient(sdkKey, opts)

            val result = client.forceRefresh()
            assertFalse(result.isSuccess)
            assertEquals(
                "Your SDK Key seems to be wrong. You can find the valid SDK Key at " +
                    "https://app.configcat.com/sdkkey.",
                result.error,
            )
            assertEquals("test", client.getValue("fakeKey", ""))
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testGetLatestOnFail() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.Forbidden)
                    }
                } as MockEngine
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals("test1", client.getValue("fakeKey", ""))
            val result = client.forceRefresh()
            assertFalse(result.isSuccess)
            assertEquals(
                "Your SDK Key seems to be wrong. You can find the valid SDK Key at " +
                    "https://app.configcat.com/sdkkey.",
                result.error,
            )
            assertEquals("test1", client.getValue("fakeKey", ""))
            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testForceRefreshLazy() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test2"), status = HttpStatusCode.OK)
                    }
                } as MockEngine
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = lazyLoad()
                }

            assertEquals("test1", client.getValue("fakeKey", ""))
            val result = client.forceRefresh()
            assertTrue(result.isSuccess)
            assertEquals("test2", client.getValue("fakeKey", ""))
            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testForceRefreshAuto() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test2"), status = HttpStatusCode.OK)
                    }
                } as MockEngine
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = autoPoll()
                }

            assertEquals("test1", client.getValue("fakeKey", ""))
            val result = client.forceRefresh()
            assertTrue(result.isSuccess)
            assertEquals("test2", client.getValue("fakeKey", ""))
            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testAutoPollFailing() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadRequest,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            assertEquals(false, client.getValue("fakeKey", false))
            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testAutoPollRefreshFailing() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.NotFound,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val result = client.forceRefresh()
            assertFalse(result.isSuccess)
            assertEquals(
                "Your SDK Key seems to be wrong. You can find the valid SDK Key at " +
                    "https://app.configcat.com/sdkkey.",
                result.error,
            )
            assertEquals(false, client.getValue("fakeKey", false))
            assertTrue(mockEngine.requestHistory.size == 1 || mockEngine.requestHistory.size == 2)
        }

    @Test
    fun testLazyFailing() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadRequest,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = lazyLoad()
                }

            assertEquals(false, client.getValue("fakeKey", false))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testLazyRefreshFailing() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.NotFound,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = lazyLoad()
                }

            val result = client.forceRefresh()
            assertFalse(result.isSuccess)
            assertEquals(
                "Your SDK Key seems to be wrong. You can find the valid SDK Key at " +
                    "https://app.configcat.com/sdkkey.",
                result.error,
            )
            assertEquals(false, client.getValue("fakeKey", false))
            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testGetAllKeys() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.MULTIPLE_BODY,
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val keys = client.getAllKeys()
            assertEquals(2, keys.size)
        }

    @Test
    fun testGetAllValues() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.MULTIPLE_BODY,
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val values = client.getAllValues()
            assertEquals(2, values.size)
            assertEquals(true, values["key1"])
            assertEquals(false, values["key2"])
        }

    @Test
    fun testGetAllValueDetails() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.MULTIPLE_BODY,
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val details = client.getAllValueDetails()
            assertEquals(2, details.size)
            assertTrue { details.elementAt(0).value as? Boolean ?: false }
            assertFalse(details.elementAt(1).value as? Boolean ?: true)
        }

    @Test
    fun testAutoPollUserAgent() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = autoPoll()
                }

            client.getValue("fakeKey", false)
            // For Js we check the query params
            if (PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE) {
                assertEquals(
                    "ConfigCat-Kotlin/a-${Constants.VERSION}",
                    mockEngine.requestHistory.last().url.parameters["sdk"],
                )
            } else {
                assertEquals(
                    "ConfigCat-Kotlin/a-${Constants.VERSION}",
                    mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
                )
            }
        }

    @Test
    fun testLazyUserAgent() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = lazyLoad()
                }

            client.getValue("fakeKey", false)
            // For Js we check the query params
            if (PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE) {
                assertEquals(
                    "ConfigCat-Kotlin/l-${Constants.VERSION}",
                    mockEngine.requestHistory.last().url.parameters["sdk"],
                )
            } else {
                assertEquals(
                    "ConfigCat-Kotlin/l-${Constants.VERSION}",
                    mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
                )
            }
        }

    @Test
    fun testManualPollUserAgent() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }

            client.forceRefresh()
            // For Js we check the query params
            if (PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE) {
                assertEquals(
                    "ConfigCat-Kotlin/m-${Constants.VERSION}",
                    mockEngine.requestHistory.last().url.parameters["sdk"],
                )
            } else {
                assertEquals(
                    "ConfigCat-Kotlin/m-${Constants.VERSION}",
                    mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
                )
            }
        }

    @Test
    fun testGetValueDetailsWithError() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.BadRequest,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val details = client.getValueDetails("fakeKey", "")

            assertEquals("", details.value)
            assertTrue(details.isDefaultValue)
            assertEquals(
                "Config JSON is not present when evaluating setting 'fakeKey'. " +
                    "Returning the `defaultValue` parameter that you specified in your application: ''.",
                details.error,
            )
            assertEquals(EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE, details.errorCode)
        }

    @Test
    fun testOnlineOffline() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    configCache = null
                    pollingMode = autoPoll { pollingInterval = 2.seconds }
                }

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 1
            }

            client.setOffline()
            assertTrue(client.isOffline)

            val result = client.forceRefresh()

            assertFalse(result.isSuccess)
            assertEquals("Client is in offline mode, it cannot initiate HTTP calls.", result.error)
            assertEquals(1, mockEngine.requestHistory.size)

            client.setOnline()
            assertFalse(client.isOffline)

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size > 1
            }
        }

    @Test
    fun testOnlineOfflineWithCache() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    configCache = InMemoryCache()
                    pollingMode = autoPoll { pollingInterval = 2.seconds }
                }

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 1
            }

            client.setOffline()
            assertTrue(client.isOffline)

            val result = client.forceRefresh()

            assertTrue(result.isSuccess)
            assertEquals(1, mockEngine.requestHistory.size)

            client.setOnline()
            assertFalse(client.isOffline)

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size > 1
            }
        }

    @Test
    fun testInitOffline() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = autoPoll { pollingInterval = 2.seconds }
                    offline = true
                }

            assertTrue(client.isOffline)

            client.forceRefresh()

            assertEquals(0, mockEngine.requestHistory.size)

            client.setOnline()
            assertFalse(client.isOffline)

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size > 1
            }
        }

    @Test
    fun testInitOfflineCallsReady() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatJsonBodyWithBoolean(true),
                        status = HttpStatusCode.OK,
                    )
                }
            var ready: ClientCacheState? = null
            ConfigCatClient(TestUtils.randomSdkKey()) {
                httpEngine = mockEngine
                pollingMode = autoPoll { pollingInterval = 2.seconds }
                offline = true
                hooks.addOnClientReady { snapshot: ConfigCatClientSnapshot -> ready = snapshot.cacheState }
            }

            assertEquals(0, mockEngine.requestHistory.size)
            TestUtils.awaitUntil {
                ready != null
            }
        }

    @Test
    fun testOfflineRefreshFromCache() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.NotModified,
                    )
                }
            val cache = SingleValueCache(Data.formatCacheEntryWithDate("test1", Clock.System.now().minus(1.days)))
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    configCache = cache
                    pollingMode = autoPoll { pollingInterval = 2.seconds }
                }

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 1
            }

            client.setOffline()
            assertTrue(client.isOffline)

            val value = client.getValue("fakeKey", "")
            assertEquals("test1", value)

            cache.write("", Data.formatCacheEntryWithDate("test2", Clock.System.now().plus(1.seconds)))

            val result = client.forceRefresh()

            assertTrue(result.isSuccess)
            assertEquals(RefreshErrorCode.NONE, result.errorCode)
            assertNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)

            val value2 = client.getValue("fakeKey", "")
            assertEquals("test2", value2)

            client.setOnline()
            assertFalse(client.isOffline)

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size > 1
            }
        }

    @Test
    fun testOfflinePollRefreshesFromCache() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.NotModified,
                    )
                }
            val cache = SingleValueCache(Data.formatCacheEntryWithDate("test1", Clock.System.now().minus(2.days)))
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    configCache = cache
                    pollingMode = autoPoll { pollingInterval = 1.seconds }
                    offline = true
                }

            client.waitForReady()

            TestUtils.awaitUntil {
                val snapshot = client.snapshot()
                val value = snapshot.getValue("fakeKey", "")
                value == "test1"
            }

            cache.write("", Data.formatCacheEntryWithDate("test2", Clock.System.now().minus(1.days)))

            TestUtils.awaitUntil {
                val snapshot = client.snapshot()
                val value = snapshot.getValue("fakeKey", "")
                value == "test2"
            }

            assertEquals(0, mockEngine.requestHistory.size)
        }

    @Test
    fun testDefaultUser() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatConfigWithRules(),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }
            client.forceRefresh()

            val user1 = ConfigCatUser("test@test1.com")
            val user2 = ConfigCatUser("test@test2.com")

            client.setDefaultUser(user1)

            var value = client.getValue("key", "")
            assertEquals("fake1", value)

            value = client.getValue("key", "", user2)
            assertEquals("fake2", value)

            client.clearDefaultUser()

            value = client.getValue("key", "")
            assertEquals("default", value)
        }

    @Test
    fun testTypedDetailsReportEvaluatedUser() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatConfigWithRules(), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }
            assertTrue(client.forceRefresh().isSuccess)
            val defaultUser = ConfigCatUser("test@test1.com")
            val explicitUser = ConfigCatUser("test@test2.com")
            client.setDefaultUser(defaultUser)
            val snapshot = client.snapshot()

            val defaultDetails = client.getValueDetails("key", "")
            assertSame(defaultUser, defaultDetails.user)
            assertEquals("fake1", defaultDetails.value)
            val explicitDetails = client.getValueDetails("key", "", explicitUser)
            assertSame(explicitUser, explicitDetails.user)
            assertEquals("fake2", explicitDetails.value)

            val snapshotDefaultDetails = snapshot.getValueDetails("key", "")
            assertSame(defaultUser, snapshotDefaultDetails.user)
            assertEquals("fake1", snapshotDefaultDetails.value)
            val snapshotExplicitDetails = snapshot.getValueDetails("key", "", explicitUser)
            assertSame(explicitUser, snapshotExplicitDetails.user)
            assertEquals("fake2", snapshotExplicitDetails.value)

            assertSame(defaultUser, client.getValueDetails("missing", "").user)
            assertSame(defaultUser, snapshot.getValueDetails("missing", "").user)
            client.clearDefaultUser()
            assertNull(client.getValueDetails("key", "").user)
            assertSame(defaultUser, snapshot.getValueDetails("key", "").user)
        }

    @Test
    fun testDefaultUserVariationId() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatConfigWithRules(),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }
            client.forceRefresh()

            val user1 = ConfigCatUser("test@test1.com")
            val user2 = ConfigCatUser("test@test2.com")

            client.setDefaultUser(user1)

            assertEquals("fakeId1", client.getValueDetails("key", "").variationId)
            assertEquals("fakeId2", client.getValueDetails("key", "", user2).variationId)

            client.clearDefaultUser()

            assertEquals("defaultId", client.getValueDetails("key", "").variationId)
        }

    @Test
    fun testEvaluationPropagatesHookCancellation() =
        runTest {
            val testLogger = EvaluationTestLogger()
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    logger = testLogger
                    flagOverrides = {
                        behavior = OverrideBehavior.LOCAL_ONLY
                        dataSource = OverrideDataSource.map(mapOf("fakeKey" to "test"))
                    }
                }
            client.hooks.addOnFlagEvaluated { throw CancellationException("cancelled hook") }

            assertFailsWith<CancellationException> { client.getValue("fakeKey", "default") }
            assertFailsWith<CancellationException> { client.getValueDetails("fakeKey", "default") }
            assertFailsWith<CancellationException> { client.getAllValues() }
            assertFailsWith<CancellationException> { client.getAllValueDetails() }
            assertFalse(testLogger.getLogList().any { it.logMessage.contains("[1002]") })
        }

    @Test
    fun testGetKeyAndValuePropagatesCacheCancellation() =
        runTest {
            val testLogger = EvaluationTestLogger()
            var cancelRead = false
            val cache =
                object : ConfigCache {
                    override suspend fun read(key: String): String? {
                        if (cancelRead) throw CancellationException("cancelled cache read")
                        return null
                    }

                    override suspend fun write(key: String, value: String) = Unit
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    logger = testLogger
                    pollingMode = manualPoll()
                    offline = true
                    configCache = cache
                }
            client.waitForReady()
            cancelRead = true
            assertFailsWith<CancellationException> { client.getKeyAndValue("variationId") }
            assertFailsWith<CancellationException> { client.getValue("fakeKey", "default") }
            assertFalse(testLogger.getLogList().any { it.logMessage.contains("[2200]") || it.logMessage.contains("[1002]") })
        }

    @Test
    fun testEvaluationAndRefreshAfterCloseWithoutCachedConfig() =
        runTest {
            for (mode in listOf(manualPoll(), lazyLoad(), autoPoll())) {
                for (closeAll in listOf(false, true)) {
                    val allowResponse = CompletableDeferred<Unit>()
                    val mockEngine =
                        MockEngine {
                            allowResponse.await()
                            respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                        }
                    val testLogger = EvaluationTestLogger()
                    val client =
                        ConfigCatClient(TestUtils.randomSdkKey()) {
                            httpEngine = mockEngine
                            pollingMode = mode
                            logger = testLogger
                        }

                    if (closeAll) ConfigCatClient.closeAll() else client.close()
                    val requestCount = mockEngine.requestHistory.size

                    assertEquals("default", client.getValue("fakeKey", "default"))
                    val details = client.getValueDetails("fakeKey", "default")
                    assertEquals("default", details.value)
                    assertEquals(EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE, details.errorCode)
                    assertTrue(testLogger.getLogList().any { it.logMessage.contains("[1000]") })
                    assertTrue(client.getAllKeys().isEmpty())
                    assertTrue(client.getAllValues().isEmpty())
                    assertTrue(client.getAllValueDetails().isEmpty())
                    assertNull(client.getKeyAndValue("variationId"))

                    val refresh = client.forceRefresh()
                    assertTrue(refresh.isSuccess)
                    assertEquals(RefreshErrorCode.NONE, refresh.errorCode)
                    assertNull(refresh.error)
                    assertEquals(requestCount, mockEngine.requestHistory.size)
                }
            }
        }

    @Test
    fun testEvaluationAfterCloseWithExpiredCachedConfig() =
        runTest {
            for (mode in listOf(manualPoll(), lazyLoad(), autoPoll())) {
                val allowResponse = CompletableDeferred<Unit>()
                val mockEngine =
                    MockEngine {
                        allowResponse.await()
                        respond(content = Data.formatJsonBodyWithString("new"), status = HttpStatusCode.OK)
                    }
                val cache = SingleValueCache(Data.formatCacheEntryWithDate("cached", Clock.System.now().minus(2.days)))
                val client =
                    ConfigCatClient(TestUtils.randomSdkKey()) {
                        httpEngine = mockEngine
                        pollingMode = mode
                        offline = true
                        configCache = cache
                    }

                assertEquals("cached", client.getValue("fakeKey", "default"))
                client.setOnline()
                client.close()
                val requestCount = mockEngine.requestHistory.size
                cache.write("", Data.formatCacheEntryWithDate("external", Clock.System.now()))

                assertEquals("cached", client.getValue("fakeKey", "default"))
                assertEquals("cached", client.getValueDetails("fakeKey", "default").value)
                assertEquals(mapOf("fakeKey" to "cached"), client.getAllValues())
                assertTrue(client.forceRefresh().isSuccess)
                assertEquals(requestCount, mockEngine.requestHistory.size)
            }
        }

    @Test
    fun testGetValueAfterCloseWithDefaultUserAndClearedUser() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = Data.formatConfigWithRules(),
                        status = HttpStatusCode.OK,
                    )
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }
            client.forceRefresh()

            val user1 = ConfigCatUser("test@test1.com")
            val user2 = ConfigCatUser("test@test2.com")

            client.setDefaultUser(user1)

            var value = client.getValue("key", "")
            assertEquals("fake1", value)

            client.close()

            client.setDefaultUser(user2)

            value = client.getValue("key", "")
            assertEquals("fake2", value)

            client.clearDefaultUser()

            value = client.getValue("key", "")
            assertEquals("default", value)
        }

    @Test
    fun testHooks() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.NotFound)
                    }
                }
            var error = ""
            var changed = false
            var ready = false
            var readyWithClientState: ClientCacheState? = null

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                    hooks.addOnConfigChanged { settings, snapshot -> changed = true }
                    hooks.addOnClientReady { snapshot: ConfigCatClientSnapshot ->
                        ready = true
                        readyWithClientState = snapshot.cacheState
                    }
                    hooks.addOnError { err -> error = err }
                }

            client.waitForReady()

            client.forceRefresh()
            client.forceRefresh()
            TestUtils.awaitUntil { ready && changed }

            assertEquals(
                "Your SDK Key seems to be wrong. You can find the valid SDK Key at " +
                    "https://app.configcat.com/sdkkey.",
                error,
            )
            assertTrue(changed)

            assertTrue(ready)
            assertEquals(ClientCacheState.NO_FLAG_DATA, readyWithClientState)
        }

    @Test
    fun testHooksSub() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.NotFound)
                    }
                }
            var error = ""
            var changed = false

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }

            client.hooks.addOnConfigChanged { settings, snapshot -> changed = true }
            client.hooks.addOnError { err -> error = err }

            client.forceRefresh()
            client.forceRefresh()

            assertEquals(
                "Your SDK Key seems to be wrong. You can find the valid SDK Key at " +
                    "https://app.configcat.com/sdkkey.",
                error,
            )
            assertTrue(changed)
        }

    @Test
    fun testReadyHookManualPollWithCache() =
        runTest {
            val cache = SingleValueCache(Data.formatCacheEntry("test"))

            var ready: ClientCacheState? = null
            var changed = false
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    pollingMode = manualPoll()
                    configCache = cache
                    hooks.addOnClientReady { snapshot: ConfigCatClientSnapshot -> ready = snapshot.cacheState }
                    hooks.addOnConfigChanged { settings, snapshot -> changed = true }
                }

            TestUtils.awaitUntil {
                ready != null
            }

            assertTrue(changed)
            assertEquals(ClientCacheState.HAS_CACHED_FLAG_DATA_ONLY, ready)
        }

    @Test
    fun testReadyHookLocalOnly() =
        runTest {

            var ready: ClientCacheState? = null

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY }
                    pollingMode = manualPoll()
                    hooks.addOnClientReady { snapshot: ConfigCatClientSnapshot -> ready = snapshot.cacheState }
                }

            assertEquals(ClientCacheState.HAS_LOCAL_OVERRIDE_FLAG_DATA_ONLY, ready)
        }

    @Test
    fun testHooksAutoPollSub() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.InternalServerError)
                    }
                }
            var error = ""
            var changed = false
            var ready: ClientCacheState? = null

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = autoPoll()
                    hooks.addOnConfigChanged { settings, snapshot -> changed = true }
                    hooks.addOnClientReady { snapshot: ConfigCatClientSnapshot -> ready = snapshot.cacheState }
                    hooks.addOnError { err -> error = err }
                }

            client.forceRefresh()
            client.forceRefresh()

            assertEquals(
                "Unexpected HTTP response was received while trying to fetch config JSON: 500 Internal Server Error",
                error,
            )
            assertTrue(changed)
            assertEquals(ClientCacheState.HAS_UP_TO_DATE_FLAG_DATA, ready)
        }

    @Test
    fun testFail400() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.BadRequest)
                    }
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }

            client.forceRefresh()
            val error = client.forceRefresh()

            assertEquals("Unexpected HTTP response was received while trying to fetch config JSON: 400 Bad Request", error.error)
            assertEquals(RefreshErrorCode.UNEXPECTED_HTTP_RESPONSE, error.errorCode)
            assertNull(error.errorException)
        }

    @Test
    fun testOnFlagEvalError() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "", status = HttpStatusCode.BadRequest)
                }
            var called = false

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                    hooks.addOnFlagEvaluated { details ->
                        called = true
                        assertTrue(details.isDefaultValue)
                        assertEquals("", details.value)
                        assertEquals("ID", details.user?.identifier)
                        assertEquals(
                            "Config JSON is not present when evaluating setting 'fakeKey'. Returning the " +
                                "`defaultValue` parameter that you specified in your application: ''.",
                            details.error,
                        )
                        assertEquals(EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE, details.errorCode)
                    }
                }

            client.forceRefresh()
            client.getValue("fakeKey", "", ConfigCatUser("ID"))

            assertTrue(called)
        }

    @Test
    fun testEvalDetails() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatConfigWithRules(), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                }

            client.forceRefresh()
            val details = client.getValueDetails("key", "", ConfigCatUser("test@test1.com"))

            assertFalse(details.isDefaultValue)
            assertEquals("fake1", details.value)
            assertEquals("key", details.key)
            assertEquals("fakeId1", details.variationId)
            assertNull(details.error)
            assertEquals("test@test1.com", details.user?.identifier)
            assertEquals(1, details.matchedTargetingRule?.conditions?.size)
            val condition = details.matchedTargetingRule?.conditions?.get(0)

            assertEquals("Identifier", condition?.userCondition?.comparisonAttribute)
            assertEquals(2, condition?.userCondition?.comparator)
            assertEquals("@test1.com", condition?.userCondition?.stringArrayValue?.get(0))
            assertEquals(EvaluationErrorCode.NONE, details.errorCode)
            assertNull(details.matchedPercentageOption)
        }

    @Test
    fun testEvalDetailsHook() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatConfigWithRules(), status = HttpStatusCode.OK)
                }
            var called = false
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = manualPoll()
                    hooks.addOnFlagEvaluated { details ->
                        assertFalse(details.isDefaultValue)
                        assertEquals("fake1", details.value)
                        assertEquals("key", details.key)
                        assertEquals("fakeId1", details.variationId)
                        assertNull(details.error)
                        assertEquals("test@test1.com", details.user?.identifier)
                        assertEquals(1, details.matchedTargetingRule?.conditions?.size)
                        val condition = details.matchedTargetingRule?.conditions?.get(0)

                        assertEquals("Identifier", condition?.userCondition?.comparisonAttribute)
                        assertEquals(2, condition?.userCondition?.comparator)
                        assertEquals("@test1.com", condition?.userCondition?.stringArrayValue?.get(0))
                        assertEquals(EvaluationErrorCode.NONE, details.errorCode)
                        assertNull(details.matchedPercentageOption)

                        called = true
                    }
                }

            client.forceRefresh()
            client.getValue("key", "", ConfigCatUser("test@test1.com"))
            assertTrue(called)
        }

    @Test
    fun testSingleton() {
        var client1 = ConfigCatClient("testSingleton") { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }
        val client2 = ConfigCatClient("testSingleton") { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }

        assertSame(client1, client2)

        ConfigCatClient.closeAll()

        client1 = ConfigCatClient("testSingleton") { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }

        assertNotSame(client1, client2)
    }

    @Test
    fun testRemoveTheClosingInstanceOnly() {
        val client1 = ConfigCatClient("testRemoveTheClosingInstanceOnly") { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }

        client1.close()

        val client2 = ConfigCatClient("testRemoveTheClosingInstanceOnly") { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }

        assertNotSame(client1, client2)

        client1.close()

        val client3 = ConfigCatClient("testRemoveTheClosingInstanceOnly") { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }

        assertSame(client2, client3)
    }

    @Test
    fun testCloseAllClosesEveryClient() =
        runTest {
            val keys = List(3) { TestUtils.randomSdkKey() }
            var hookCalls = 0
            val clients =
                keys.map { key ->
                    ConfigCatClient(key) {
                        flagOverrides = {
                            behavior = OverrideBehavior.LOCAL_ONLY
                            dataSource = OverrideDataSource.map(mapOf("fakeKey" to "test"))
                        }
                        hooks.addOnFlagEvaluated { hookCalls++ }
                    }
                }

            ConfigCatClient.closeAll()
            ConfigCatClient.closeAll()

            clients.forEachIndexed { index, client ->
                assertTrue(client.isClosed())
                assertEquals("test", client.getValue("fakeKey", "default"))
                val replacement =
                    ConfigCatClient(keys[index]) {
                        flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY }
                    }
                assertNotSame(client, replacement)
                client.close()
                assertFalse(replacement.isClosed())
            }
            assertEquals(0, hookCalls)
        }

    @Test
    fun testClose() {
        val client1 = ConfigCatClient(TestUtils.randomSdkKey()) { flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY } }
        assertFalse(client1.isClosed())
        client1.close()
        assertTrue(client1.isClosed())
    }

    @Test
    fun testSDKKeyIsNotEmpty() {
        val exception =
            assertFailsWith(IllegalArgumentException::class, block = {
                ConfigCatClient("")
            })
        assertEquals("SDK Key cannot be empty.", exception.message)
    }

    @Test
    fun testSDKKeyIsValid() {
        val mockEngine =
            MockEngine {
                respond(
                    content = Data.formatJsonBodyWithBoolean(true),
                    status = HttpStatusCode.OK,
                )
            }
        // TEST VALID KEYS
        var client =
            ConfigCatClient("sdk-key-90123456789012/1234567890123456789012") {
                httpEngine = mockEngine
            }
        assertNotNull(client)
        client =
            ConfigCatClient("configcat-sdk-1/sdk-key-90123456789012/1234567890123456789012") {
                httpEngine = mockEngine
            }
        assertNotNull(client)
        client =
            ConfigCatClient("configcat-proxy/sdk-key-90123456789012") {
                baseUrl = "https://my-configcat-proxy"
                httpEngine = mockEngine
            }
        assertNotNull(client)

        ConfigCatClient.closeAll()

        // TEST INVALID KEYS
        val wrongSDKKeys: List<String> =
            listOf(
                "sdk-key-90123456789012",
                "sdk-key-9012345678901/1234567890123456789012",
                "sdk-key-90123456789012/123456789012345678901",
                "sdk-key-90123456789012/12345678901234567890123",
                "sdk-key-901234567890123/1234567890123456789012",
                "configcat-sdk-1/sdk-key-90123456789012",
                "configcat-sdk-1/sdk-key-9012345678901/1234567890123456789012",
                "configcat-sdk-1/sdk-key-90123456789012/123456789012345678901",
                "configcat-sdk-1/sdk-key-90123456789012/12345678901234567890123",
                "configcat-sdk-1/sdk-key-901234567890123/1234567890123456789012",
                "configcat-sdk-2/sdk-key-90123456789012/1234567890123456789012",
                "configcat-proxy/",
                "configcat-proxy/sdk-key-90123456789012",
            )
        wrongSDKKeys.forEach {
            val exception =
                assertFailsWith(IllegalArgumentException::class, block = {
                    ConfigCatClient(it)
                })
            assertEquals("SDK Key '$it' is invalid.", exception.message)
        }

        val exception =
            assertFailsWith(IllegalArgumentException::class, block = {
                ConfigCatClient("configcat-proxy/") { baseUrl = "https://my-configcat-proxy" }
            })
        assertEquals("SDK Key 'configcat-proxy/' is invalid.", exception.message)

        // TEST OverrideBehaviour.localOnly skip sdkKey validation
        client =
            ConfigCatClient("sdk-key-90123456789012") {
                flagOverrides = { behavior = OverrideBehavior.LOCAL_ONLY }
            }

        assertNotNull(client)

        ConfigCatClient.closeAll()
    }

    @Test
    fun testSpecialCharactersWorks() =
        runTest {
            // override content with configcat-sdk-1/PKDVCLf-Hq-h-kCzMp-L7Q/u28_1qNyZ0Wz-ldYHIU7-g
            val mockEngine =
                MockEngine {
                    respond(
                        content = specialCharacterContent,
                        status = HttpStatusCode.OK,
                    )
                }

            val client =
                ConfigCatClient("configcat-sdk-1/PKDVCLf-Hq-h-kCzMp-L7Q/u28_1qNyZ0Wz-ldYHIU7-g") {
                    httpEngine = mockEngine
                }
            // äöüÄÖÜçéèñışğâ¢™✓😀
            val specialCharacters = "äöüÄÖÜçéèñışğâ¢™✓\uD83D\uDE00"

            val user = ConfigCatUser(specialCharacters)

            assertEquals(specialCharacters, client.getValue("specialCharacters", "NOT_CAT", user))

            assertEquals(specialCharacters, client.getValue("specialCharactersHashed", "NOT_CAT", user))

            ConfigCatClient.closeAll()
        }

    @Test
    fun testGetValueValidTypes() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = testGetValueTypes,
                        status = HttpStatusCode.OK,
                    )
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }
            // String
            assertEquals("fakeValueString", client.getValue("fakeKeyString", "default", null))
            // Boolean
            assertEquals(true, client.getValue("fakeKeyBoolean", false, null))
            // Int
            assertEquals(1, client.getValue("fakeKeyInt", 0, null))
            // Double
            assertEquals(2.1, client.getValue("fakeKeyDouble", 1.1, null))

            // getValue allows null.
            val value1 = client.getValue<Boolean?>("wrongKey", null, null)
            assertNull(value1)

            // getAnyValue allows null.
            val value2 = client.getAnyValue("wrongKey", null, null)
            assertNull(value2)

            // getAnyValue allows any default value.
            val defaultValue = ConfigCatUser("testId")
            val value3 = client.getAnyValue("wrongKey", defaultValue, null)
            assertEquals(defaultValue, value3)
        }

    @Test
    fun testGetValueInvalidTypes() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = testGetValueTypes,
                        status = HttpStatusCode.OK,
                    )
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            // In case of JS the float is converted to an accepted type, in this case skip this test
            if (!(PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE)) {
                // Float
                val floatException =
                    assertFailsWith(
                        exceptionClass = IllegalArgumentException::class,
                        block = { client.getValue("fakeKeyString", 3.14f) },
                    )
                assertEquals(
                    "Only the following types are supported: String, Boolean, Int, Double (both nullable and non-nullable).",
                    floatException.message,
                )
            }

            // Object
            val exception =
                assertFailsWith(
                    exceptionClass = IllegalArgumentException::class,
                    block = { client.getValue("fakeKeyString", ConfigCatUser("testId")) },
                )
            assertEquals(
                "Only the following types are supported: String, Boolean, Int, Double (both nullable and non-nullable).",
                exception.message,
            )
        }

    @Test
    fun testGetValueDetailsValidTypes() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = testGetValueTypes,
                        status = HttpStatusCode.OK,
                    )
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }
            // String
            assertEquals("fakeValueString", client.getValueDetails("fakeKeyString", "default", null).value)
            // Boolean
            assertEquals(true, client.getValueDetails("fakeKeyBoolean", false, null).value)
            // Int
            assertEquals(1, client.getValueDetails("fakeKeyInt", 0, null).value)
            // Double
            assertEquals(2.1, client.getValueDetails("fakeKeyDouble", 1.1, null).value)

            // getValue allows null.
            val value1 = client.getValueDetails<Boolean?>("wrongKey", null, null).value
            assertNull(value1)

            // getAnyValue allows null.
            val value2 = client.getAnyValueDetails("wrongKey", null, null).value
            assertNull(value2)

            // getAnyValue allows any default value.
            val defaultValue = ConfigCatUser("testId")
            val value3 = client.getAnyValueDetails("wrongKey", defaultValue, null).value
            assertEquals(defaultValue, value3)
        }

    @Test
    fun testGetValueDetailsInvalidTypes() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = testGetValueTypes,
                        status = HttpStatusCode.OK,
                    )
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            // In case of JS the float is converted to an accepted type, in this case skip this test
            if (!(PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE)) {
                // Float
                val floatException =
                    assertFailsWith(
                        exceptionClass = IllegalArgumentException::class,
                        block = { client.getValueDetails("fakeKeyString", 3.14f) },
                    )
                assertEquals(
                    "Only the following types are supported: String, Boolean, Int, Double (both nullable and non-nullable).",
                    floatException.message,
                )
            }

            // Object
            val exception =
                assertFailsWith(
                    exceptionClass = IllegalArgumentException::class,
                    block = { client.getValueDetails("fakeKeyString", ConfigCatUser("testId")) },
                )
            assertEquals(
                "Only the following types are supported: String, Boolean, Int, Double (both nullable and non-nullable).",
                exception.message,
            )
        }

    @Test
    fun testFlagKeyAndVariationIdValidation() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(
                        content = testGetValueTypes,
                        status = HttpStatusCode.OK,
                    )
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                }

            val exceptionGetValue =
                assertFailsWith(
                    exceptionClass = IllegalArgumentException::class,
                    block = { client.getValue("", "default", null) },
                )
            assertEquals("'key' cannot be empty.", exceptionGetValue.message)

            val exceptionGetValueDetails =
                assertFailsWith(
                    exceptionClass = IllegalArgumentException::class,
                    block = { client.getValueDetails("", "default", null) },
                )
            assertEquals("'key' cannot be empty.", exceptionGetValueDetails.message)

            val exceptionGetKeyAndValue =
                assertFailsWith(
                    exceptionClass = IllegalArgumentException::class,
                    block = { client.getKeyAndValue("") },
                )
            assertEquals("'variationId' cannot be empty.", exceptionGetKeyAndValue.message)
        }

    @Test
    fun testWaitForReadyCompletesOnClose() =
        runTest {
            for (closeAll in listOf(false, true)) {
                val requestStarted = CompletableDeferred<Unit>()
                val allowResponse = CompletableDeferred<Unit>()
                val mockEngine =
                    MockEngine {
                        requestStarted.complete(Unit)
                        allowResponse.await()
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                val client =
                    ConfigCatClient(TestUtils.randomSdkKey()) {
                        httpEngine = mockEngine
                        pollingMode = autoPoll { maxInitWaitTime = 60.seconds }
                    }
                val waiters = List(3) { async(start = CoroutineStart.UNDISPATCHED) { client.waitForReady() } }
                requestStarted.await()

                if (closeAll) ConfigCatClient.closeAll() else client.close()

                assertTrue(client.isClosed())
                assertEquals(List(3) { ClientCacheState.NO_FLAG_DATA }, waiters.awaitAll())
                assertEquals(ClientCacheState.NO_FLAG_DATA, client.waitForReady())
            }
        }

    @Test
    fun testCancelledReadyWaiterDoesNotCancelInitialization() =
        runTest {
            val requestStarted = CompletableDeferred<Unit>()
            val allowResponse = CompletableDeferred<Unit>()
            val mockEngine =
                MockEngine {
                    requestStarted.complete(Unit)
                    allowResponse.await()
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = autoPoll { maxInitWaitTime = 60.seconds }
                }
            val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) { client.waitForReady() }
            val waitingCaller = async(start = CoroutineStart.UNDISPATCHED) { client.waitForReady() }
            requestStarted.await()
            cancelledWaiter.cancel()
            assertFailsWith<CancellationException> { cancelledWaiter.await() }

            allowResponse.complete(Unit)
            assertEquals(ClientCacheState.HAS_UP_TO_DATE_FLAG_DATA, waitingCaller.await())
            assertEquals(ClientCacheState.HAS_UP_TO_DATE_FLAG_DATA, client.waitForReady())
        }

    @Test
    fun testHookRegistrationDuringDispatchUsesSnapshot() =
        runTest {
            var originalCalls = 0
            var newCalls = 0
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    flagOverrides = {
                        behavior = OverrideBehavior.LOCAL_ONLY
                        dataSource = OverrideDataSource.map(mapOf("fakeKey" to "test"))
                    }
                }
            client.hooks.addOnFlagEvaluated {
                originalCalls++
                client.hooks.addOnFlagEvaluated { newCalls++ }
            }

            assertEquals("test", client.getValue("fakeKey", "default"))
            assertEquals(1, originalCalls)
            assertEquals(0, newCalls)
            assertEquals("test", client.getValue("fakeKey", "default"))
            assertEquals(2, originalCalls)
            assertEquals(1, newCalls)
        }

    @Test
    fun testWaitForReady() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                }

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    pollingMode = autoPoll()
                }

            val clientCacheState = client.waitForReady()

            assertEquals(ClientCacheState.HAS_UP_TO_DATE_FLAG_DATA, clientCacheState)
        }

    private val testGetValueTypes =
        """
        {
           "p":{
              "s":"test-salt",
              "u":"test"
           },
           "f":{
              "fakeKeyString":{
                 "t":1,
                 "v":{
                    "s":"fakeValueString"
                 },
                 "s":0,
                 "p":[
                    
                 ],
                 "r":[
                    
                 ]
              },
              "fakeKeyInt":{
                 "t":2,
                 "v":{
                    "i":1
                 },
                 "s":0,
                 "p":[
                    
                 ],
                 "r":[
                    
                 ]
              },
              "fakeKeyDouble":{
                 "t":3,
                 "v":{
                    "d":2.1
                 },
                 "s":0,
                 "p":[
                    
                 ],
                 "r":[
                    
                 ]
              },
              "fakeKeyBoolean":{
                 "t":0,
                 "v":{
                    "b":true
                 },
                 "s":0,
                 "p":[
                    
                 ],
                 "r":[
                    
                 ]
              }
           }
        }
        """.trimIndent()

    private val specialCharacterContent = """
        {
           "p":{
              "u":"https://cdn-global.configcat.com",
              "r":0,
              "s":"ABWpFwDcdChe8DCLRnfe1qcRzFaRWqFKifbGCBnkHTU="
           },
           "f":{
              "specialCharacters":{
                 "t":1,
                 "r":[
                    {
                       "c":[
                          {
                             "u":{
                                "a":"Identifier",
                                "c":30,
                                "l":[
                                   "äöüÄÖÜçéèñışğâ¢™✓😀"
                                ]
                             }
                          }
                       ],
                       "s":{
                          "v":{
                             "s":"äöüÄÖÜçéèñışğâ¢™✓😀"
                          },
                          "i":"1238ed4f"
                       }
                    }
                 ],
                 "v":{
                    "s":"NOT_CAT"
                 },
                 "i":"6a20318f"
              },
              "specialCharactersHashed":{
                 "t":1,
                 "r":[
                    {
                       "c":[
                          {
                             "u":{
                                "a":"Identifier",
                                "c":22,
                                "l":[
                                   "40_4e37b40f1a89cf05c99a9451f6baa1d149a79c5f9a9a3793a6782c8eed9f605d"
                                ]
                             }
                          }
                       ],
                       "s":{
                          "v":{
                             "s":"äöüÄÖÜçéèñışğâ¢™✓😀"
                          },
                          "i":"bb95d969"
                       }
                    }
                 ],
                 "v":{
                    "s":"NOT_CAT"
                 },
                 "i":"33f810a1"
              }
           }
        }
    """
}
