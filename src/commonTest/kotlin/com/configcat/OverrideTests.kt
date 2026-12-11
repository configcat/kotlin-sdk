package com.configcat

import com.configcat.evaluation.EvaluationTestLogger
import com.configcat.model.Condition
import com.configcat.model.Config
import com.configcat.model.PercentageOption
import com.configcat.model.Preferences
import com.configcat.model.ServedValue
import com.configcat.model.Setting
import com.configcat.model.SettingValue
import com.configcat.model.TargetingRule
import com.configcat.model.UserCondition
import com.configcat.override.OverrideBehavior
import com.configcat.override.OverrideDataSource
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OverrideTests {
    @AfterTest
    fun tearDown() {
        ConfigCatClient.closeAll()
    }

    @Test
    fun testConfigAvailabilityWithOverrides() =
        runTest {
            for (behavior in OverrideBehavior.entries) {
                for (remoteAvailable in listOf(false, true)) {
                    for (localAvailable in listOf(false, true)) {
                        val testLogger = EvaluationTestLogger()
                        val readySnapshot = CompletableDeferred<ConfigCatClientSnapshot>()
                        val mockEngine = MockEngine { respond(content = """{"p":null,"f":{}}""", status = HttpStatusCode.OK) }
                        val client =
                            ConfigCatClient(TestUtils.randomSdkKey()) {
                                httpEngine = mockEngine
                                pollingMode = manualPoll()
                                logger = testLogger
                                hooks.addOnClientReady { readySnapshot.complete(it) }
                                flagOverrides = {
                                    this.behavior = behavior
                                    dataSource =
                                        OverrideDataSource.map(
                                            if (localAvailable) mapOf("local" to true) else emptyMap(),
                                        )
                                }
                            }
                        client.waitForReady()
                        val initialExpectedError =
                            if (behavior == OverrideBehavior.LOCAL_ONLY || localAvailable) {
                                EvaluationErrorCode.SETTING_KEY_MISSING
                            } else {
                                EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE
                            }
                        assertEquals(initialExpectedError, readySnapshot.await().getValueDetails("missing", false).errorCode)
                        if (remoteAvailable && behavior != OverrideBehavior.LOCAL_ONLY) {
                            assertTrue(client.forceRefresh().isSuccess)
                        }

                        val available = behavior == OverrideBehavior.LOCAL_ONLY || remoteAvailable || localAvailable
                        val expectedError =
                            if (available) EvaluationErrorCode.SETTING_KEY_MISSING else EvaluationErrorCode.CONFIG_JSON_NOT_AVAILABLE
                        assertEquals(expectedError, client.getValueDetails("missing", false).errorCode)
                        assertEquals(expectedError, client.snapshot().getValueDetails("missing", false).errorCode)
                        testLogger.resetLogList()

                        client.getAllKeys()
                        client.getAllValues()
                        client.getAllValueDetails()
                        client.snapshot().getAllKeys()
                        assertEquals(
                            if (available) 0 else 4,
                            testLogger.getLogList().count { it.logMessage.contains("[1000]") },
                        )
                        client.close()
                    }
                }
            }
        }

    @Test
    fun testUnavailableSettingsCopyPreservesAvailability() {
        assertTrue(SettingResult.empty.copy().isEmpty())
    }

    @Test
    fun testLocalOnly() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithBoolean(false), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    flagOverrides = {
                        behavior = OverrideBehavior.LOCAL_ONLY
                        dataSource =
                            OverrideDataSource.map(
                                mapOf(
                                    "enabledFeature" to true,
                                    "disabledFeature" to false,
                                    "intSetting" to 5,
                                    "doubleSetting" to 3.14,
                                    "stringSetting" to "test",
                                ),
                            )
                    }
                }

            assertEquals(true, client.getValue("enabledFeature", false))
            assertEquals(false, client.getValue("disabledFeature", true))
            assertEquals(5, client.getValue("intSetting", 0))
            assertEquals(3.14, client.getValue("doubleSetting", 0.0))
            assertEquals("test", client.getValue("stringSetting", ""))
            assertEquals(0, mockEngine.requestHistory.size)
        }

    @Test
    fun testLocalOverRemote() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithBoolean(false), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    flagOverrides = {
                        behavior = OverrideBehavior.LOCAL_OVER_REMOTE
                        dataSource =
                            OverrideDataSource.map(
                                mapOf(
                                    "fakeKey" to true,
                                    "nonexisting" to true,
                                ),
                            )
                    }
                }

            assertEquals(true, client.getValue("fakeKey", false))
            assertEquals(true, client.getValue("nonexisting", false))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testRemoteOverLocal() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithBoolean(false), status = HttpStatusCode.OK)
                }
            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    flagOverrides = {
                        behavior = OverrideBehavior.REMOTE_OVER_LOCAL
                        dataSource =
                            OverrideDataSource.map(
                                mapOf(
                                    "fakeKey" to true,
                                    "nonexisting" to true,
                                ),
                            )
                    }
                }

            assertEquals(false, client.getValue("fakeKey", true))
            assertEquals(true, client.getValue("nonexisting", false))
            assertEquals(1, mockEngine.requestHistory.size)
        }

    @Test
    fun testHashedStartsEndsWithComparisonLengths() =
        runTest {
            for (comparator in 22..25) {
                for (length in listOf(-5, Int.MIN_VALUE, 0, 5, 6)) {
                    val hash = ("test-saltfakeKey").encodeToByteArray().sha256Hex()
                    val config =
                        """
                        {
                          "p":{"u":"test","s":"test-salt"},
                          "f":{"fakeKey":{
                            "t":1,"v":{"s":"noMatch"},"i":"defaultId",
                            "r":[{
                              "c":[{"u":{"a":"Identifier","c":$comparator,"l":["${length}_$hash"]}}],
                              "s":{"v":{"s":"match"},"i":"matchId"}
                            }]
                          }}
                        }
                        """.trimIndent().parseConfigJson()
                    val client =
                        ConfigCatClient(TestUtils.randomSdkKey()) {
                            flagOverrides = {
                                behavior = OverrideBehavior.LOCAL_ONLY
                                dataSource = OverrideDataSource.config(config)
                            }
                        }
                    val user = ConfigCatUser("hello")
                    val details = client.getValueDetails("fakeKey", "fallback", user)
                    val description = "comparator=$comparator, length=$length"
                    if (length < 0) {
                        assertEquals(EvaluationErrorCode.INVALID_CONFIG_MODEL, details.errorCode, description)
                        assertEquals("fallback", details.value, description)
                        assertTrue(details.isDefaultValue, description)
                        assertEquals("fallback", client.getValue("fakeKey", "fallback", user), description)
                    } else {
                        val negated = comparator == 23 || comparator == 25
                        val matches = (length == 0) != negated
                        assertEquals(EvaluationErrorCode.NONE, details.errorCode, description)
                        assertEquals(if (matches) "match" else "noMatch", details.value, description)
                    }
                    client.close()
                }
            }
        }

    @Test
    fun testSettingOverride() =
        runTest {
            val mockEngine =
                MockEngine {
                    respond(content = Data.formatJsonBodyWithBoolean(false), status = HttpStatusCode.OK)
                }

            val user = ConfigCatUser("test@test1.com")

            val client =
                ConfigCatClient(TestUtils.randomSdkKey()) {
                    httpEngine = mockEngine
                    flagOverrides = {
                        behavior = OverrideBehavior.LOCAL_ONLY
                        dataSource =
                            OverrideDataSource.config(
                                config =
                                    Config(
                                        preferences = Preferences(baseUrl = "test", salt = "test-salt"),
                                        settings =
                                            mapOf(
                                                "noRuleOverride" to
                                                    Setting(
                                                        1,
                                                        "",
                                                        null,
                                                        null,
                                                        SettingValue(stringValue = "noRule"),
                                                        "myVariationId",
                                                    ),
                                                "ruleOverride" to
                                                    Setting(
                                                        1,
                                                        "",
                                                        null,
                                                        arrayOf(
                                                            TargetingRule(
                                                                conditions =
                                                                    arrayOf(
                                                                        Condition(
                                                                            UserCondition(
                                                                                "Identifier",
                                                                                2,
                                                                                stringArrayValue = arrayOf("@test1"),
                                                                            ),
                                                                            null,
                                                                            null,
                                                                        ),
                                                                    ),
                                                                null,
                                                                ServedValue(
                                                                    SettingValue(stringValue = "ruleMatch"),
                                                                    "ruleVariationId",
                                                                ),
                                                            ),
                                                        ),
                                                        SettingValue(stringValue = "noMatch"),
                                                        "myVariationId",
                                                    ),
                                                "percentageOverride" to
                                                    Setting(
                                                        1,
                                                        null,
                                                        arrayOf(
                                                            PercentageOption(75, SettingValue(stringValue = "A"), "percentageAVariationID"),
                                                            PercentageOption(25, SettingValue(stringValue = "B"), "percentageAVariationID"),
                                                        ),
                                                        emptyArray(),
                                                        SettingValue(stringValue = "noMatch"),
                                                        "myVariationId",
                                                    ),
                                            ),
                                    ),
                            )
                    }
                }

            assertEquals("noRule", client.getValue("noRuleOverride", ""))
            assertEquals("ruleMatch", client.getValue("ruleOverride", "", user))
            assertEquals("B", client.getValue("percentageOverride", "", user))
            assertEquals(0, mockEngine.requestHistory.size)
        }
}
