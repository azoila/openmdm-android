package com.openmdm.agent.util

import com.google.common.truth.Truth.assertThat
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ResumableApkDownloaderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val trim = ResumableApkDownloader.SYNC_INTERVAL_BYTES.toInt()
    private val apk = ByteArray(trim * 4) { (it % 251).toByte() }
    private val hash = "ABC123"
    private lateinit var partDir: File
    private lateinit var destination: File
    private val partFile get() = File(partDir, "com.app_abc123.part")

    @Before
    fun setUp() {
        partDir = folder.newFolder("parts")
        destination = File(folder.root, "out.apk")
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun downloader(attempts: Int = 1) = ResumableApkDownloader(partDir, attempts, 0)

    private fun url() = server.url("/apk").toString()

    /** Serves [apk] honouring Range, like S3. */
    private fun serveRanges() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = rangeResponse(request)
        }
    }

    private fun rangeResponse(request: RecordedRequest): MockResponse {
        val range = request.getHeader("Range")
            ?: return MockResponse().setBody(Buffer().write(apk))
        val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
        return MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Range", "bytes $start-${apk.size - 1}/${apk.size}")
            .setBody(Buffer().write(apk, start, apk.size - start))
    }

    @Test
    fun `fresh download writes the whole file and leaves no part`() {
        serveRanges()

        downloader().download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
        assertThat(partFile.exists()).isFalse()
        assertThat(server.takeRequest().getHeader("Range")).isNull()
    }

    @Test
    fun `a part left by a power cut resumes, minus the unsynced tail`() {
        val before = trim * 3
        partFile.writeBytes(apk.copyOf(before))
        serveRanges()

        downloader().download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
        assertThat(server.takeRequest().getHeader("Range")).isEqualTo("bytes=${before - trim}-")
    }

    @Test
    fun `garbage in the unsynced tail doesn't reach the final file`() {
        val partial = apk.copyOf(trim * 2)
        partial.fill(0, trim + 1, partial.size)
        partFile.writeBytes(partial)
        serveRanges()

        downloader().download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
    }

    @Test
    fun `a connection dropped midway continues from what arrived`() {
        var dropped = false
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (dropped) return rangeResponse(request)
                dropped = true
                return rangeResponse(request).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            }
        }

        downloader(attempts = 2).download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
        assertThat(server.takeRequest().getHeader("Range")).isNull()
        assertThat(server.takeRequest().getHeader("Range")).isNotNull()
    }

    @Test
    fun `Range survives our download redirect`() {
        partFile.writeBytes(apk.copyOf(trim * 3))
        val target = MockWebServer()
        target.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = rangeResponse(request)
        }
        target.start()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.url("/signed").toString()))

        downloader().download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
        assertThat(target.takeRequest().getHeader("Range")).isEqualTo("bytes=${trim * 2}-")
        target.shutdown()
    }

    @Test
    fun `a server that ignores Range restarts cleanly`() {
        partFile.writeBytes(ByteArray(trim * 3) { 9 })
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))

        downloader().download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
    }

    @Test
    fun `a 206 at the wrong offset is never appended`() {
        partFile.writeBytes(apk.copyOf(trim * 3))
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-9/${apk.size}").setBody("0123456789")
        )
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))

        downloader(attempts = 2).download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
    }

    @Test
    fun `a rejected range drops the part and starts over`() {
        partFile.writeBytes(apk.copyOf(trim * 3))
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))

        downloader(attempts = 2).download(url(), "com.app", hash, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
    }

    @Test
    fun `an expired link keeps the part for the next command`() {
        partFile.writeBytes(apk.copyOf(trim * 3))
        server.enqueue(MockResponse().setResponseCode(403))

        assertThrows(IOException::class.java) {
            downloader().download(url(), "com.app", hash, destination)
        }

        assertThat(partFile.length()).isEqualTo((trim * 2).toLong())
        assertThat(destination.exists()).isFalse()
    }

    @Test
    fun `a part from another version of the package is deleted`() {
        val other = File(partDir, "com.app_old.part").apply { writeBytes(ByteArray(10)) }
        val otherPackage = File(partDir, "com.app_extra_x.part").apply { writeBytes(ByteArray(10)) }
        serveRanges()

        downloader().download(url(), "com.app", hash, destination)

        assertThat(other.exists()).isFalse()
        assertThat(otherPackage.exists()).isTrue()
    }

    @Test
    fun `without a hash nothing is resumed`() {
        File(partDir, "com.app_nohash.part").writeBytes(apk.copyOf(trim * 3))
        serveRanges()

        downloader().download(url(), "com.app", null, destination)

        assertThat(destination.readBytes()).isEqualTo(apk)
        assertThat(server.takeRequest().getHeader("Range")).isNull()
    }
}
