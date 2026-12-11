package com.configcat

import com.configcat.fetch.RefreshErrorCode
import com.configcat.model.Entry
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class ConfigServiceTests {
    @AfterTest
    fun tearDown() {
        Services.reset()
    }

    @Test
    fun testAutoPollGet() =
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
            val service = Services.createConfigService(mockEngine, autoPoll { pollingInterval = 2.seconds })

            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            TestUtils.awaitUntil {
                val result2 = service.getSettings()
                result2.settings["fakeKey"]?.settingValue?.stringValue == "test2"
            }

            assertTrue(mockEngine.requestHistory.size in 2..3)
        }

    @Test
    fun testAutoPollGetFailed() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.BadGateway)
                    }
                } as MockEngine
            val service = Services.createConfigService(mockEngine, autoPoll { pollingInterval = 2.seconds })

            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            TestUtils.awaitUntil {
                val result2 = service.getSettings()
                result2.settings["fakeKey"]?.settingValue?.stringValue == "test1" && mockEngine.requestHistory.size in 2..3
            }
        }

    @Test
    fun testAutoOnConfigChanged() =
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
            val service =
                Services.createConfigService(
                    mockEngine,
                    autoPoll {
                        pollingInterval = 2.seconds
                    },
                )

            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            assertTrue(mockEngine.requestHistory.size in 1..2)
        }

    @Test
    fun testLazyGet() =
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
            val service = Services.createConfigService(mockEngine, lazyLoad { cacheRefreshInterval = 2.seconds })

            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            TestUtils.awaitUntil {
                val result2 = service.getSettings()
                result2.settings["fakeKey"]?.settingValue?.stringValue == "test2"
            }

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testLazyGetFailed() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.BadGateway)
                    }
                } as MockEngine
            val service = Services.createConfigService(mockEngine, lazyLoad { cacheRefreshInterval = 2.seconds })

            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            TestUtils.awaitUntil {
                val result2 = service.getSettings()
                result2.settings["fakeKey"]?.settingValue?.stringValue == "test1" && mockEngine.requestHistory.size == 2
            }
        }

    @Test
    fun testManualPollGet() =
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
            val service = Services.createConfigService(mockEngine, manualPoll())

            service.refresh()
            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            service.refresh()
            val result2 = service.getSettings()
            assertEquals("test2", result2.settings["fakeKey"]?.settingValue?.stringValue)

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testManualPollFailed() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.BadGateway)
                    }
                } as MockEngine
            val service = Services.createConfigService(mockEngine, manualPoll())

            service.refresh()
            val result = service.getSettings()
            assertEquals("test1", result.settings["fakeKey"]?.settingValue?.stringValue)

            service.refresh()
            val result2 = service.getSettings()
            assertEquals("test1", result2.settings["fakeKey"]?.settingValue?.stringValue)

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testCacheWritePropagatesCancellationException() =
        runTest {
            val cache =
                object : ConfigCache {
                    override suspend fun read(key: String): String? = null

                    override suspend fun write(key: String, value: String) {
                        throw CancellationException("cancelled cache write")
                    }
                }
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val service = Services.createConfigService(mockEngine, manualPoll(), cache)

            assertFailsWith<CancellationException> { service.refresh() }
        }

    @Test
    fun testCloseDuringEvaluationReturnsEmptySettings() =
        runTest {
            val requestStarted = CompletableDeferred<Unit>()
            val allowResponse = CompletableDeferred<Unit>()
            val mockEngine =
                MockEngine {
                    requestStarted.complete(Unit)
                    allowResponse.await()
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val service = Services.createConfigService(mockEngine, lazyLoad())
            val evaluation = async { service.getSettings() }

            requestStarted.await()
            service.close()

            assertTrue(evaluation.await().isEmpty())
        }

    @Test
    fun testCloseDuringRefreshReturnsCachedResult() =
        runTest {
            val requestStarted = CompletableDeferred<Unit>()
            val allowResponse = CompletableDeferred<Unit>()
            val mockEngine =
                MockEngine {
                    requestStarted.complete(Unit)
                    allowResponse.await()
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val service = Services.createConfigService(mockEngine, manualPoll())
            val refresh = async { service.refresh() }

            requestStarted.await()
            service.close()

            val result = refresh.await()
            assertTrue(result.isSuccess)
            assertEquals(RefreshErrorCode.NONE, result.errorCode)
            assertNull(result.error)
            assertNull(result.errorException)
        }

    @Test
    fun testCallerCancellationAfterCloseStillPropagates() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val service = Services.createConfigService(mockEngine, manualPoll())
            service.close()
            val checksCompleted = CompletableDeferred<Unit>()

            val evaluation =
                async {
                    currentCoroutineContext().cancel()
                    assertFailsWith<CancellationException> { service.getSettings() }
                    assertFailsWith<CancellationException> { service.refresh() }
                    checksCompleted.complete(Unit)
                }
            assertFailsWith<CancellationException> { evaluation.await() }
            assertTrue(checksCompleted.isCompleted)
        }

    @Test
    fun testConcurrentRefreshSharesFetchWhenCallerIsCancelled() =
        runTest {
            val allowResponse = CompletableDeferred<Unit>()
            val requestCount = AtomicInt(0)
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        requestCount.fetchAndAdd(1)
                        allowResponse.await()
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine
            val service = Services.createConfigService(mockEngine, manualPoll())

            val cancelledCaller = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { service.refresh() }
            TestUtils.awaitUntil { requestCount.load() == 1 }
            val waitingCaller = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { service.refresh() }
            cancelledCaller.cancelAndJoin()
            assertFailsWith<CancellationException> { cancelledCaller.await() }
            val laterCaller = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { service.refresh() }

            try {
                assertEquals(1, requestCount.load())
            } finally {
                allowResponse.complete(Unit)
            }

            assertTrue(waitingCaller.await().isSuccess)
            assertTrue(laterCaller.await().isSuccess)
            assertEquals(1, requestCount.load())
        }

    @Test
    fun testAutoPollInitWaitTimeTimeout() =
        runTest {
            val mockEngine =
                MockEngine {
                    delay(5.seconds)
                    respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                }

            val ts = TimeSource.Monotonic
            val start = ts.markNow()
            val service =
                Services.createConfigService(
                    mockEngine,
                    autoPoll {
                        pollingInterval = 60.seconds
                        maxInitWaitTime = 1.seconds
                    },
                )

            val result = service.getSettings()
            val elapsed = ts.markNow() - start
            assertNull(result.settings["fakeKey"]?.settingValue?.stringValue)
            assertTrue(elapsed.inWholeSeconds in 1..2)
        }

    @Test
    fun testNullCache() =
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
            val service = Services.createConfigService(mockEngine, autoPoll { pollingInterval = 1.seconds }, null)

            TestUtils.awaitUntil {
                service.getSettings().settings.values.first().settingValue.stringValue == "test2"
            }

            assertTrue(mockEngine.requestHistory.size in 2..3)
        }

    @Test
    fun testAutoPollInitWaitTimeTimeoutReturnsWithCached() =
        runTest {
            val mockEngine =
                MockEngine {
                    delay(5.seconds)
                    respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                }
            val cache = SingleValueCache(Data.formatCacheEntryWithDate("test", Clock.System.now().minus(1.days)))
            val ts = TimeSource.Monotonic
            val start = ts.markNow()
            val service =
                Services.createConfigService(
                    mockEngine,
                    autoPoll {
                        pollingInterval = 60.seconds
                        maxInitWaitTime = 1.seconds
                    },
                    cache,
                )
            val result = service.getSettings()
            val elapsed = ts.markNow() - start
            assertEquals("test", result.settings["fakeKey"]?.settingValue?.stringValue)
            println(elapsed)
            assertTrue(elapsed.inWholeSeconds in 1..2)
        }

    @Test
    fun testAutoPollCacheWrite() =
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
            val cache = InMemoryCache()
            Services.createConfigService(mockEngine, autoPoll { pollingInterval = 2.seconds }, cache)

            TestUtils.awaitUntil {
                !cache.store.values.isEmpty() && cache.store.values.first().contains("test1")
            }

            TestUtils.awaitUntil {
                !cache.store.values.isEmpty() && cache.store.values.first().contains("test2")
            }

            assertTrue(mockEngine.requestHistory.size in 2..3)
        }

    @Test
    fun testPollIntervalRespectsCacheExpiration() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val cache = SingleValueCache(Data.formatCacheEntry("test"))
            val service = Services.createConfigService(mockEngine, autoPoll { pollingInterval = 1.seconds }, cache)

            val setting = service.getSettings().settings["fakeKey"]
            assertEquals("test", setting?.settingValue?.stringValue)

            assertEquals(0, mockEngine.requestHistory.size)

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 1
            }
        }

    @Test
    fun testPollsWhenCacheExpired() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val cache = SingleValueCache(Data.formatCacheEntryWithDate("test", Clock.System.now().minus(5.seconds)))
            val service = Services.createConfigService(mockEngine, autoPoll { pollingInterval = 1.seconds }, cache)

            val setting = service.getSettings().settings["fakeKey"]
            assertEquals("test1", setting?.settingValue?.stringValue)

            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testAutoPollOnlineOffline() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val service = Services.createConfigService(mockEngine, autoPoll { pollingInterval = 1.seconds })

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 1
            }

            service.offline()
            TestUtils.wait(2.seconds)

            assertEquals(1, mockEngine.requestHistory.size)
            service.online()

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 2
            }
        }

    @Test
    fun testAutoPollInitOffline() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val service =
                Services.createConfigService(mockEngine, autoPoll { pollingInterval = 1.seconds }, offline = true)

            TestUtils.wait(2.seconds)

            assertEquals(0, mockEngine.requestHistory.size)
            service.online()

            TestUtils.awaitUntil {
                mockEngine.requestHistory.size == 2
            }
        }

    @Test
    fun testInitWaitTimeIgnoredWhenCacheIsNotExpired() =
        runTest {
            val mockEngine =
                MockEngine {
                    delay(5.seconds)
                    respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                }
            val ts = TimeSource.Monotonic
            val start = ts.markNow()
            val cache = SingleValueCache(Data.formatCacheEntry("test"))
            val service =
                Services.createConfigService(
                    mockEngine,
                    autoPoll {
                        pollingInterval = 60.seconds
                        maxInitWaitTime = 1.seconds
                    },
                    cache,
                )
            val result = service.getSettings()
            val elapsed = ts.markNow() - start
            assertEquals("test", result.settings["fakeKey"]?.settingValue?.stringValue)
            assertTrue(elapsed.inWholeSeconds < 1)
        }

    @Test
    fun testLazyCacheWrite() =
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
            val cache = InMemoryCache()
            val service = Services.createConfigService(mockEngine, lazyLoad { cacheRefreshInterval = 2.seconds }, cache)

            service.getSettings()
            assertTrue(cache.store.values.first().contains("test1"))

            TestUtils.awaitUntil {
                service.getSettings()
                cache.store.values.first().contains("test2")
            }

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testCacheExpirationRespectedInTTLCalc() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val cache = SingleValueCache(Data.formatCacheEntry("test"))
            val service =
                Services.createConfigService(
                    mockEngine,
                    lazyLoad {
                        cacheRefreshInterval = 1.seconds
                    },
                    cache,
                )
            service.getSettings()
            service.getSettings()

            assertEquals(0, mockEngine.requestHistory.size)
            TestUtils.wait(1.seconds)

            service.getSettings()
            service.getSettings()

            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testCacheExpirationRespectedInTTLCalc304() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "", status = HttpStatusCode.NotModified)
                }
            val cache = SingleValueCache(Data.formatCacheEntry("test"))
            val service =
                Services.createConfigService(
                    mockEngine,
                    lazyLoad {
                        cacheRefreshInterval = 1.seconds
                    },
                    cache,
                )
            service.getSettings()
            service.getSettings()

            assertEquals(0, mockEngine.requestHistory.size)
            TestUtils.wait(1.seconds)

            service.getSettings()
            service.getSettings()

            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testNotModifiedDoesNotRefreshEntryReplacedDuringFetch() =
        assertResponseDoesNotRefreshEntryReplacedDuringFetch(HttpStatusCode.NotModified, RefreshErrorCode.NONE)

    @Test
    fun testNonTransientErrorDoesNotRefreshEntryReplacedDuringFetch() =
        assertResponseDoesNotRefreshEntryReplacedDuringFetch(HttpStatusCode.NotFound, RefreshErrorCode.INVALID_SDK_KEY)

    private fun assertResponseDoesNotRefreshEntryReplacedDuringFetch(
        status: HttpStatusCode,
        expectedErrorCode: RefreshErrorCode,
    ) =
        runTest {
            val requestedETag = CompletableDeferred<String?>()
            val allowResponse = CompletableDeferred<Unit>()
            val mockEngine =
                MockEngine { request ->
                    requestedETag.complete(request.headers[HttpHeaders.IfNoneMatch] ?: request.url.parameters["ccetag"])
                    allowResponse.await()
                    respond(content = "", status = status)
                }
            val now = Clock.System.now()
            val original = Data.formatCacheEntryWithDate("original", now.minus(120.seconds))
            val replacement = Data.formatCacheEntryWithDate("replacement", now.minus(60.seconds))
            val cache = SingleValueCache(original)
            val service = Services.createConfigService(mockEngine, manualPoll(), cache)
            val refresh = async { service.refresh() }
            val replacementFetchTime = Entry.fromString(replacement).fetchTime

            try {
                assertEquals("original", requestedETag.await())
                cache.write(service.cacheKey, replacement)
                val settings = service.getSettings()
                assertEquals("replacement", settings.settings["fakeKey"]?.settingValue?.stringValue)
                assertEquals(replacementFetchTime, settings.fetchTime)
            } finally {
                allowResponse.complete(Unit)
            }

            val result = refresh.await()
            assertEquals(expectedErrorCode, result.errorCode)
            assertEquals(expectedErrorCode == RefreshErrorCode.NONE, result.isSuccess)
            assertEquals(replacementFetchTime, service.getInMemoryState().settingResult.fetchTime)
            assertEquals(replacement, cache.read(service.cacheKey))
        }

    @Test
    fun testOlderExternalCacheEntryDoesNotReplaceNewerInMemoryEntry() =
        runTest {
            val mockEngine = MockEngine { error("Manual polling should not make a request") }
            val now = Clock.System.now()
            val newerEntry = Data.formatCacheEntryWithDate("newer", now)
            val olderEntry = Data.formatCacheEntryWithDate("older", now.minus(60.seconds))
            val cache = SingleValueCache(newerEntry)
            val service = Services.createConfigService(mockEngine, manualPoll(), cache)
            val newerSettings = service.getSettings()
            assertEquals("newer", newerSettings.settings["fakeKey"]?.settingValue?.stringValue)

            cache.write(service.cacheKey, olderEntry)
            val settings = service.getSettings()
            assertEquals("newer", settings.settings["fakeKey"]?.settingValue?.stringValue)
            assertEquals(newerSettings.fetchTime, settings.fetchTime)
            assertEquals(0, mockEngine.requestHistory.size)
        }

    @Test
    fun testReloadCacheAfterFetchingWithoutETag() =
        runTest {
            val cache = SingleValueCache("")
            val fetchEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                }
            val original = Services.createConfigService(fetchEngine, manualPoll(), cache)
            assertTrue(original.refresh().isSuccess)
            val cached = Entry.fromString(cache.read(original.cacheKey))
            assertEquals("", cached.eTag)
            assertEquals("test", cached.config.settings?.get("fakeKey")?.settingValue?.stringValue)
            original.close()

            val offlineEngine = MockEngine { error("Offline service should not make a request") }
            val restored = Services.createConfigService(offlineEngine, manualPoll(), cache, offline = true)
            val settings = restored.getSettings()
            assertEquals("test", settings.settings["fakeKey"]?.settingValue?.stringValue)
            assertEquals(cached.fetchTime, settings.fetchTime)
            assertEquals(0, offlineEngine.requestHistory.size)
        }

    @Test
    fun testCacheTTLRespectsExternalCache() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithString("test_remote"), status = HttpStatusCode.OK)
                }
            val cache = SingleValueCache(Data.formatCacheEntryWithETag("test_local", "etag"))
            val service =
                Services.createConfigService(
                    mockEngine,
                    lazyLoad {
                        cacheRefreshInterval = 1.seconds
                    },
                    cache,
                )
            assertEquals("test_local", service.getSettings().settings["fakeKey"]?.settingValue?.stringValue)
            assertEquals(0, mockEngine.requestHistory.size)
            TestUtils.wait(1.seconds)

            cache.write("", Data.formatCacheEntryWithETag("test_local2", "etag2"))
            assertEquals("test_local2", service.getSettings().settings["fakeKey"]?.settingValue?.stringValue)
            assertEquals(0, mockEngine.requestHistory.size)
        }

    @Test
    fun testLazyOnlineOffline() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val service = Services.createConfigService(mockEngine, lazyLoad { cacheRefreshInterval = 1.seconds })

            service.getSettings()

            assertEquals(1, mockEngine.requestHistory.size)
            service.offline()

            TestUtils.wait(1.5.seconds)
            service.getSettings()

            assertEquals(1, mockEngine.requestHistory.size)
            service.online()
            service.getSettings()

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testLazyInitOffline() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val service =
                Services.createConfigService(mockEngine, lazyLoad { cacheRefreshInterval = 1.seconds }, offline = true)

            service.getSettings()

            assertEquals(0, mockEngine.requestHistory.size)

            TestUtils.wait(1.5.seconds)
            service.getSettings()

            assertEquals(0, mockEngine.requestHistory.size)
            service.online()
            service.getSettings()

            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testManualCacheWrite() =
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
            val cache = InMemoryCache()
            val service = Services.createConfigService(mockEngine, manualPoll(), cache)

            service.refresh()
            assertTrue(cache.store.values.first().contains("test1"))

            service.refresh()
            assertTrue(cache.store.values.first().contains("test2"))

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testManualOnlineOffline() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val service = Services.createConfigService(mockEngine, manualPoll())

            service.refresh()

            assertEquals(1, mockEngine.requestHistory.size)

            service.offline()
            service.refresh()

            assertEquals(1, mockEngine.requestHistory.size)

            service.online()
            service.refresh()

            assertEquals(2, mockEngine.requestHistory.size)
        }

    @Test
    fun testManualInitOffline() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val service = Services.createConfigService(mockEngine, manualPoll(), offline = true)

            service.refresh()

            assertEquals(0, mockEngine.requestHistory.size)

            service.refresh()

            assertEquals(0, mockEngine.requestHistory.size)

            service.online()
            service.refresh()

            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testEnsureManualNotInitiatesHTTP() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
                }
            val service = Services.createConfigService(mockEngine, manualPoll())

            val result = service.getSettings()
            assertNull(result.settings["fakeKey"]?.settingValue?.stringValue)

            assertEquals(0, mockEngine.requestHistory.size)
        }

    @Test
    fun testCacheKey() {
        val mockEngine =
            MockEngine {
                respond(content = Data.formatJsonBodyWithString("test1"), status = HttpStatusCode.OK)
            }
        val configCatOptions = ConfigCatOptions()
        // Test Data: SDKKey "configcat-sdk-1/TEST_KEY-0123456789012/1234567890123456789012", HASH "f83ba5d45bceb4bb704410f51b704fb6dfa19942"
        configCatOptions.sdkKey = "configcat-sdk-1/TEST_KEY-0123456789012/1234567890123456789012"
        val service = Services.createConfigService(mockEngine, options = configCatOptions)
        assertEquals("f83ba5d45bceb4bb704410f51b704fb6dfa19942", service.cacheKey)

        // Test Data: SDKKey "configcat-sdk-1/TEST_KEY2-123456789012/1234567890123456789012", HASH "da7bfd8662209c8ed3f9db96daed4f8d91ba5876"
        configCatOptions.sdkKey = "configcat-sdk-1/TEST_KEY2-123456789012/1234567890123456789012"
        val service2 = Services.createConfigService(mockEngine, options = configCatOptions)
        assertEquals("da7bfd8662209c8ed3f9db96daed4f8d91ba5876", service2.cacheKey)
    }

    @Test
    fun testStateMonitor() =
        runTest {
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = Data.formatJsonBodyWithString("test"), status = HttpStatusCode.OK)
                    }
                } as MockEngine

            val opts = ConfigCatOptions()
            val monitor = TestStateMonitor()
            opts.stateMonitor = monitor
            val service = Services.createConfigService(mockEngine, options = opts)

            assertFalse(service.isOffline)

            monitor.isInValidState.store(false)
            monitor.notifyListeners()

            assertTrue(service.isOffline)

            monitor.isInValidState.store(true)
            monitor.notifyListeners()

            assertFalse(service.isOffline)

            service.offline()
            assertTrue(service.isOffline)

            monitor.isInValidState.store(false)
            monitor.notifyListeners()

            assertTrue(service.isOffline)

            monitor.isInValidState.store(true)
            monitor.notifyListeners()

            assertTrue(service.isOffline)

            service.online()

            assertFalse(service.isOffline)

            service.close()
        }
}
