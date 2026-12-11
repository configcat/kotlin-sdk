package com.configcat

import com.configcat.evaluation.EvaluationTestLogger
import com.configcat.fetch.RefreshErrorCode
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.PlatformUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ConfigFetcherTests {
    @AfterTest
    fun tearDown() {
        Services.reset()
    }

    @Test
    fun testFetchPropagatesCancellationException() =
        runTest {
            val testLogger = EvaluationTestLogger()
            val mockEngine = MockEngine { throw CancellationException("cancelled fetch") }
            val options = ConfigCatOptions().apply { logger = testLogger }
            val fetcher = Services.createFetcher(mockEngine, options = options)

            assertFailsWith<CancellationException> { fetcher.fetch("") }
            assertFalse(testLogger.getLogList().any { it.logMessage.contains("[1103]") })
        }

    @Test
    fun testCancelledFetchCallerPropagatesCancellation() =
        runTest {
            val requestStarted = CompletableDeferred<Unit>()
            val allowResponse = CompletableDeferred<Unit>()
            val mockEngine =
                MockEngine {
                    requestStarted.complete(Unit)
                    allowResponse.await()
                    respond(content = TEST_BODY, status = HttpStatusCode.OK)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val fetch = async { fetcher.fetch("") }
            requestStarted.await()
            fetch.cancel()
            assertFailsWith<CancellationException> { fetch.await() }
        }

    @Test
    fun testFetchSuccess() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = TEST_BODY, status = HttpStatusCode.OK)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFetched)
            assertEquals("fakeValue", result.entry.config.settings?.get("fakeKey")?.settingValue?.stringValue)
            assertEquals(1, mockEngine.requestHistory.size)
            assertEquals(RefreshErrorCode.NONE, result.errorCode)
            assertNull(result.errorException)
        }

    @Test
    fun testFetchNotModified() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "", status = HttpStatusCode.NotModified)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isNotModified)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.NONE, result.errorCode)
            assertNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testFetchFailed() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "", status = HttpStatusCode.BadGateway)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.UNEXPECTED_HTTP_RESPONSE, result.errorCode)
            assertNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testFetchBadJson() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "{", status = HttpStatusCode.OK)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.INVALID_HTTP_RESPONSE_CONTENT, result.errorCode)
            assertNotNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testFetchBlankBody() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "   ", status = HttpStatusCode.OK)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.INVALID_HTTP_RESPONSE_CONTENT, result.errorCode)
            assertNotNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testFetchCreatedIsUnexpectedHttpResponse() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = TEST_BODY, status = HttpStatusCode.Created)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.UNEXPECTED_HTTP_RESPONSE, result.errorCode)
            assertNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testFetchNotFound() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = "", status = HttpStatusCode.NotFound)
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.INVALID_SDK_KEY, result.errorCode)
            assertNull(result.errorException)
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testFetchTimeout() =
        runTest {
            val mockEngine =
                MockEngine {
                    delay(3000)
                    respond(content = TEST_BODY, status = HttpStatusCode.OK)
                }
            val opts = ConfigCatOptions()
            opts.requestTimeout = 1.seconds
            val fetcher = Services.createFetcher(mockEngine, options = opts)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertTrue(result.entry.isEmpty())
            assertEquals(RefreshErrorCode.HTTP_REQUEST_TIMEOUT, result.errorCode)
            assertNotNull(result.errorException)
        }

    @Test
    fun testFetchNotModifiedETag() =
        runTest {
            val eTag = "test"
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = TEST_BODY, status = HttpStatusCode.OK, headersOf(Pair("ETag", listOf(eTag))))
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.NotModified)
                    }
                } as MockEngine
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFetched)
            assertFalse(result.entry.isEmpty())
            assertEquals(eTag, result.entry.eTag)
            assertEquals(1, mockEngine.requestHistory.size)

            val resultNotModified = fetcher.fetch(eTag)

            assertTrue(resultNotModified.isNotModified)
            assertTrue(resultNotModified.entry.isEmpty())
            assertEquals(2, mockEngine.requestHistory.size)
            // For Js we run a separate test
            if (PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE) {
                assertEquals(eTag, mockEngine.requestHistory.last().url.parameters["ccetag"])
            } else {
                assertEquals(eTag, mockEngine.requestHistory.last().headers["If-None-Match"])
            }
        }

    @Test
    fun testFetchParams() =
        runTest {
            // For Js we run a separate test
            if (PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE) {
                return@runTest
            }
            val eTag = "test"
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = TEST_BODY, status = HttpStatusCode.OK, headersOf(Pair("ETag", listOf(eTag))))
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.NotModified)
                    }
                } as MockEngine
            val fetcher = Services.createFetcher(mockEngine)
            fetcher.fetch("")

            assertEquals(1, mockEngine.requestHistory.size)
            assertEquals(
                "ConfigCat-Kotlin/a-${Constants.VERSION}",
                mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
            )
            assertEquals(null, mockEngine.requestHistory.last().headers["If-None-Match"])

            fetcher.fetch(eTag)

            assertEquals(2, mockEngine.requestHistory.size)
            assertEquals(
                "ConfigCat-Kotlin/a-${Constants.VERSION}",
                mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
            )
            assertEquals(eTag, mockEngine.requestHistory.last().headers["If-None-Match"])
        }

    @Test
    fun testFetchParamsWithHTTP2Headers() =
        runTest {
            // For Js we run a separate test
            if (PlatformUtils.IS_BROWSER || PlatformUtils.IS_NODE) {
                return@runTest
            }
            val eTag = "test"
            val mockEngine =
                MockEngine.create {
                    this.addHandler {
                        respond(content = TEST_BODY, status = HttpStatusCode.OK, headersOf(Pair("etag", listOf(eTag))))
                    }
                    this.addHandler {
                        respond(content = "", status = HttpStatusCode.NotModified)
                    }
                } as MockEngine
            val fetcher = Services.createFetcher(mockEngine)
            fetcher.fetch("")

            assertEquals(1, mockEngine.requestHistory.size)
            assertEquals(
                "ConfigCat-Kotlin/a-${Constants.VERSION}",
                mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
            )
            assertEquals(null, mockEngine.requestHistory.last().headers["If-None-Match"])

            fetcher.fetch(eTag)

            assertEquals(2, mockEngine.requestHistory.size)
            assertEquals(
                "ConfigCat-Kotlin/a-${Constants.VERSION}",
                mockEngine.requestHistory.last().headers["X-ConfigCat-UserAgent"],
            )
            assertEquals(eTag, mockEngine.requestHistory.last().headers["If-None-Match"])
        }

    @Test
    fun testFetchForbiddenLogContainsCfRayId() =
        runTest {
            val cfRayId = "abc123-IAD"
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.Forbidden,
                        headers = headersOf("CF-RAY" to listOf(cfRayId))
                    )
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertEquals(RefreshErrorCode.INVALID_SDK_KEY, result.errorCode)
            assertEquals(cfRayId, result.cfRayId)
            assertNotNull(result.error)
            assertTrue(result.error!!.contains(cfRayId))
        }

    @Test
    fun testFetchNotModifiedLogContainsCfRayId() =
        runTest {
            val cfRayId = "def456-FRA"
            val mockEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.NotModified,
                        headers = headersOf("CF-RAY" to listOf(cfRayId))
                    )
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isNotModified)
            assertEquals(cfRayId, result.cfRayId)
        }

    @Test
    fun testFetchOkInvalidBodyLogContainsCfRayId() =
        runTest {
            val cfRayId = "ghi789-SIN"
            val mockEngine =
                MockEngine {
                    respond(
                        content = "{ invalid json",
                        status = HttpStatusCode.OK,
                        headers = headersOf("CF-RAY" to listOf(cfRayId))
                    )
                }
            val fetcher = Services.createFetcher(mockEngine)
            val result = fetcher.fetch("")

            assertTrue(result.isFailed)
            assertEquals(RefreshErrorCode.INVALID_HTTP_RESPONSE_CONTENT, result.errorCode)
            assertEquals(cfRayId, result.cfRayId)
            assertNotNull(result.errorException)
        }

    companion object {
        const val TEST_BODY =
            """{
   "p":{
      "u":"https://cdn-global.configcat.com",
      "s":"test-slat"
   },
   "f":{
      "fakeKey":{
         "t":1,
         "v":{
            "s":"fakeValue"
         },
         "p":[
            
         ],
         "r":[
            
         ],
         "a":""
      }
   },
   "s":[
      
   ]
}"""
    }
}
