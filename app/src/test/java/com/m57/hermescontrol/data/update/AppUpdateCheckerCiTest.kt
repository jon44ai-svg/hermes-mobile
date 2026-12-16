package com.m57.hermescontrol.data.update

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** Network contract for the fork CI rolling release (`ci-latest`). */
class AppUpdateCheckerCiTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun checker(): AppUpdateChecker =
        AppUpdateChecker(
            client = OkHttpClient(),
            apiBaseUrl = server.url("/repos/jon44ai-svg/hermes-mobile").toString(),
            nowMs = { System.currentTimeMillis() },
            metadataTtlMs = 60_000L,
        )

    private fun enqueue(
        body: String,
        code: Int = 200,
    ) {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    }

    @Test
    fun fetchLatestCiBuild_readsPublishedVersionAndApk() =
        runTest {
            enqueue(releaseJson())

            val info = checker().fetchLatestCiBuild()

            assertEquals(
                "/repos/jon44ai-svg/hermes-mobile/releases/tags/ci-latest",
                server.takeRequest().path,
            )
            assertEquals("4.6.0-ci.101", info?.tagName)
            assertEquals(100101, info?.ciVersionCode)
            assertEquals("https://example.com/hermes-mobile-ci.apk", info?.apkAsset?.browserDownloadUrl)
            assertEquals("CI build of feat/ci-apk-auto-updates at a692dcea", info?.body)
        }

    @Test
    fun fetchLatestCiBuild_missingRollingReleaseReturnsNull() =
        runTest {
            enqueue("", code = 404)

            assertNull(checker().fetchLatestCiBuild())
        }

    @Test
    fun fetchLatestCiBuild_malformedManifestFails() =
        runTest {
            enqueue(releaseJson(body = "not json"))

            val failure = runCatching { checker().fetchLatestCiBuild() }.exceptionOrNull()

            assertTrue(failure is IOException)
        }

    @Test
    fun fetchLatestCiBuild_incompleteManifestFails() =
        runTest {
            enqueue(
                releaseJson(
                    body =
                        """
                        {
                          "branch": "feat/ci-apk-auto-updates",
                          "sha": "a692dcea",
                          "version_name": "4.6.0-ci.101",
                          "version_code": 0
                        }
                        """.trimIndent(),
                ),
            )

            val failure = runCatching { checker().fetchLatestCiBuild() }.exceptionOrNull()

            assertTrue(failure is IOException)
        }

    private fun releaseJson(
        body: String = MANIFEST_BODY,
    ): String =
        """
        {
          "tag_name": "ci-latest",
          "draft": false,
          "prerelease": true,
          "body": ${JsonPrimitive(body)},
          "assets": [
            {
              "name": "hermes-mobile-ci.apk",
              "size": 5,
              "browser_download_url": "https://example.com/hermes-mobile-ci.apk"
            }
          ]
        }
        """.trimIndent()

    private companion object {
        val MANIFEST_BODY =
            """
            {
              "branch": "feat/ci-apk-auto-updates",
              "sha": "a692dcea",
              "version_name": "4.6.0-ci.101",
              "version_code": 100101,
              "run_id": 123,
              "run_number": 101,
              "published_at": "2026-12-16T00:00:00Z"
            }
            """.trimIndent()
    }
}
