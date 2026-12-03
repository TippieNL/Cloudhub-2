package nl.tippie.cloudhub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.CloudHubClient
import nl.tippie.cloudhub.net.InMemoryCookieStore
import nl.tippie.cloudhub.net.PinnedCertificates
import nl.tippie.cloudhub.ui.FilesState
import nl.tippie.cloudhub.ui.FilesViewModel
import nl.tippie.cloudhub.ui.LoadState
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opening folders, against a server that answers when the test says so.
 *
 * No CloudHub needed: a few lines of HTTP over a socket stand in for the
 * listing route, so which answer arrives first is the test's to choose --
 * which is the whole of what these are about.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FolderLoadTest {

    private val main = Executors.newSingleThreadExecutor()
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val workers = Executors.newCachedThreadPool()

    /** Holds the answer for "/slow" until it is opened. */
    private val slowGate = CountDownLatch(1)
    private val slowAsked = CountDownLatch(1)
    private val slowAnswered = CountDownLatch(1)

    /** Every folder asked for, in order. */
    private val asked = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile private var brokenFails = true

    @Before fun setUp() {
        Dispatchers.setMain(main.asCoroutineDispatcher())
        workers.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                workers.execute { answer(socket) }
            }
        }
    }

    @After fun tearDown() {
        slowGate.countDown()
        server.close()
        workers.shutdownNow()
        Dispatchers.resetMain()
        main.shutdownNow()
    }

    /** One request, one answer, and the connection closed. */
    private fun answer(socket: Socket) = socket.use {
        val reader = socket.getInputStream().bufferedReader()
        val target = reader.readLine()?.split(' ')?.getOrNull(1) ?: return
        while (reader.readLine()?.isNotEmpty() == true) Unit
        val query = target.substringAfter('?', "").split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        val folder = query["path"] ?: "/"
        asked += folder
        val (status, body) = when (folder) {
            "/slow" -> {
                slowAsked.countDown()
                slowGate.await(10, TimeUnit.SECONDS)
                200 to listing(folder, "late.txt")
            }
            "/broken" ->
                if (brokenFails) 500 to """{"error":{"code":"BOOM","message":"It broke"}}"""
                else 200 to listing(folder, "mended.txt")
            else -> 200 to listing(folder, "here.txt")
        }
        val bytes = body.toByteArray()
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
        if (folder == "/slow") slowAnswered.countDown()
    }

    private fun listing(folder: String, name: String) =
        """[{"name":"$name","path":"${folder.trimEnd('/')}/$name","isDirectory":false,"size":1}]"""

    private fun model() = FilesViewModel(
        CloudHubApi(
            "http://127.0.0.1:${server.localPort}/",
            CloudHubClient(InMemoryCookieStore(), object : PinnedCertificates {
                override fun isPinned(fingerprint: String) = false
            }),
        )
    )

    private fun FilesViewModel.await(what: (FilesState) -> Boolean): FilesState =
        runBlocking { withTimeout(10_000) { state.first(what) } }

    @Test
    fun `the folder opened last is the one shown, whichever answer arrives last`() {
        val model = model()
        model.open("/slow")
        // On its way, and the server sitting on it.
        assertTrue(slowAsked.await(10, TimeUnit.SECONDS))
        model.open("/fast")
        model.await { it.path == "/fast" && it.load == LoadState.READY }

        // Now the first folder's answer: it must be thrown away, not shown.
        slowGate.countDown()
        assertTrue(slowAnswered.await(10, TimeUnit.SECONDS))
        Thread.sleep(300)
        runBlocking(main.asCoroutineDispatcher()) { }

        val state = model.state.value
        assertEquals("/fast", state.path)
        assertEquals(listOf("/fast/here.txt"), state.entries.map { it.path })
        assertEquals(LoadState.READY, state.load)
    }

    @Test
    fun `Retry after a folder failed tries that folder, not the one before it`() {
        val model = model()
        model.open("/")
        model.await { it.path == "/" && it.load == LoadState.READY }

        model.open("/broken")
        val failed = model.await { it.load == LoadState.FAILED }
        // Named above the error, so Up and Back start from it as well.
        assertEquals("/broken", failed.path)
        assertEquals("It broke", failed.loadError)

        brokenFails = false
        model.retry()
        val mended = model.await { it.load == LoadState.READY }
        assertEquals("/broken", mended.path)
        assertEquals(listOf("/broken/mended.txt"), mended.entries.map { it.path })
    }

    @Test
    fun `a refresh while a folder is on its way refreshes that folder`() {
        val model = model()
        model.open("/")
        model.await { it.path == "/" && it.load == LoadState.READY }

        model.open("/slow")
        assertTrue(slowAsked.await(10, TimeUnit.SECONDS))
        // An upload finishing, a rename elsewhere: anything that refreshes.
        // The folder on screen is still "/" -- it changes when the listing
        // arrives -- but the one asked for is "/slow".
        model.refresh()
        slowGate.countDown()
        val arrived = model.await { it.load == LoadState.READY && it.path != "/" }
        assertEquals("/slow", arrived.path)
        assertEquals(listOf("/slow/late.txt"), arrived.entries.map { it.path })
        // And the folder being left was never fetched again in its place.
        assertEquals(1, asked.count { it == "/" }, asked.toString())
    }
}
