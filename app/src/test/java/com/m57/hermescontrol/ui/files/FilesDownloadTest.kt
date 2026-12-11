package com.m57.hermescontrol.ui.files

import com.m57.hermescontrol.data.model.ManagedFileEntry
import com.m57.hermescontrol.data.remote.GatewayFile
import com.m57.hermescontrol.data.remote.GatewayFileResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class FilesDownloadTest {
    private val testDispatcher = StandardTestDispatcher()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `downloadToCache streams the entry into the cache and clears the busy path`() =
        runTest(testDispatcher) {
            val cacheDir = tempFolder.newFolder("shared_files")
            val cached = File(cacheDir, "a.txt").apply { writeText("hi") }
            val entry = ManagedFileEntry(name = "a.txt", path = "/home/me/a.txt", size = 2L)
            var requested: Pair<String, File>? = null
            val viewModel =
                FilesViewModel(
                    ioDispatcher = testDispatcher,
                    fetchFile = { path, dir ->
                        requested = path to dir
                        val file = GatewayFile(name = "a.txt", mimeType = "text/plain", cacheFile = cached)
                        GatewayFileResult.Success(file)
                    },
                )

            var result: GatewayFileResult? = null
            viewModel.downloadToCache(entry, cacheDir) { result = it }

            assertEquals("/home/me/a.txt", viewModel.uiState.value.openingPath)
            advanceUntilIdle()

            assertEquals("/home/me/a.txt" to cacheDir, requested)
            assertTrue(result is GatewayFileResult.Success)
            assertSame(cached, (result as GatewayFileResult.Success).file.cacheFile)
            assertNull(viewModel.uiState.value.openingPath)
        }

    @Test
    fun `downloadToCache hands back a failure and still clears the busy path`() =
        runTest(testDispatcher) {
            val cacheDir = tempFolder.newFolder("shared_files")
            val viewModel =
                FilesViewModel(
                    ioDispatcher = testDispatcher,
                    fetchFile = { _, _ -> GatewayFileResult.TooLarge },
                )
            val entry = ManagedFileEntry(name = "huge.bin", path = "/home/me/huge.bin")

            var result: GatewayFileResult? = null
            viewModel.downloadToCache(entry, cacheDir) { result = it }
            advanceUntilIdle()

            assertSame(GatewayFileResult.TooLarge, result)
            assertNull(viewModel.uiState.value.openingPath)
        }
}
