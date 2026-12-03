package nl.tippie.cloudhub

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.tippie.cloudhub.net.ApiError
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.CloudHubClient
import nl.tippie.cloudhub.net.CodeChannel
import nl.tippie.cloudhub.net.InMemoryCookieStore
import nl.tippie.cloudhub.net.PinnedCertificates
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Two-step verification by email against a real, running CloudHub that sends
 * its codes by email (Cloudhub-web): the app's calls end to end, codes and all.
 *
 * Needs that server pointed at a stand-in SMTP server that writes down what it
 * receives -- Cloudhub-web's tests/http/smtp_sink.php -- and the file it writes:
 *
 *     php tests/http/smtp_sink.php 2525 /tmp/sink &
 *     SMTP_HOST=127.0.0.1 SMTP_PORT=2525 SMTP_ENCRYPTION=none MAIL_FROM_ADDRESS=codes@example.test \
 *       php -S 127.0.0.1:8902 -t public router.php
 *     CLOUDHUB_TEST_EMAIL_2FA_URL=http://127.0.0.1:8902 \
 *     CLOUDHUB_TEST_MAIL_SINK=/tmp/sink/received.jsonl gradle test
 *
 * Without both it skips, like TwoFactorIntegrationTest without its outbox.
 * It signs in as the administrator (CLOUDHUB_TEST_USER/PASS) only to create an
 * account of its own and to delete it afterwards. Each run uses fresh
 * addresses, so the server's per-address limit starts empty.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class TwoFactorEmailIntegrationTest {

    companion object {
        private val baseUrl: String? = System.getenv("CLOUDHUB_TEST_EMAIL_2FA_URL")
        private val sink: File? = System.getenv("CLOUDHUB_TEST_MAIL_SINK")?.let(::File)
        private val adminUser = System.getenv("CLOUDHUB_TEST_USER") ?: "admin"
        private val adminPass = System.getenv("CLOUDHUB_TEST_PASS") ?: "smoke-test-pass-123"

        private val stamp = System.currentTimeMillis().toString().takeLast(8)
        private val username = "appmail_$stamp"
        private const val PASSWORD = "app-mail-pass-123456"
        /** Addresses of our own each run, on a domain reserved for examples. */
        private val address = "app.$stamp@example.org"
        private val moved = "app.moved.$stamp@example.org"
        private fun masked(email: String) = email.first() + "•••" + email.substring(email.indexOf('@'))

        private lateinit var admin: Pair<CloudHubApi, CloudHubClient>
        private var userId = 0
        private var ready = false

        private var signedIn: CloudHubApi? = null
        private var recoveryCodes: List<String> = emptyList()

        private fun newApi(): Pair<CloudHubApi, CloudHubClient> {
            val client = CloudHubClient(InMemoryCookieStore(), object : PinnedCertificates {
                override fun isPinned(fingerprint: String) = false
            })
            return CloudHubApi(baseUrl!!, client) to client
        }

        private fun adminCall(method: String, route: String, body: String?): String {
            val (api, client) = admin
            val request = Request.Builder()
                .url(api.url(route))
                .method(method, body?.toRequestBody("application/json".toMediaType()))
                .header("X-CSRF-Token", client.csrfToken)
                .build()
            client.okHttp.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) fail("$method $route: HTTP ${response.code} $text")
                return text
            }
        }

        @BeforeClass
        @JvmStatic
        fun setUp() {
            if (baseUrl == null || sink == null) return
            admin = newApi()
            runBlocking {
                assertTrue(admin.first.login(adminUser, adminPass).success, "the administrator could not sign in")
            }
            val created = adminCall("POST", "/api/users",
                """{"username":"$username","password":"$PASSWORD","role":"editor"}""")
            userId = Json.parseToJsonElement(created).jsonObject["id"]!!.jsonPrimitive.int
            ready = true
        }

        @AfterClass
        @JvmStatic
        fun tearDown() {
            if (ready && userId > 0) runCatching { adminCall("DELETE", "/api/users/$userId", "{}") }
        }

        /** How many messages the stand-in has taken for [to] so far. */
        private fun mailsTo(to: String): List<String> = (if (sink!!.exists()) sink.readLines() else emptyList())
            .mapNotNull { line -> runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() }
            .filter { m -> m["to"]?.jsonArray?.any { it.jsonPrimitive.content.equals(to, ignoreCase = true) } == true }
            .map { it["data"]!!.jsonPrimitive.content }

        /** The newest code emailed to [to]: on a line of its own in the body, as the server writes it. */
        private fun latestCode(to: String): String {
            val message = mailsTo(to).lastOrNull() ?: fail("nothing in ${sink!!.path} for $to")
            val body = message.substringAfter("\r\n\r\n")
            return Regex("""(?m)^ {4}(\d{6})\r?$""").find(body)?.groupValues?.get(1) ?: fail("no code in the email to $to")
        }
    }

    private fun requireServer() {
        assumeTrue("set CLOUDHUB_TEST_EMAIL_2FA_URL and CLOUDHUB_TEST_MAIL_SINK to run the email two-step tests",
            baseUrl != null && sink != null)
        assertTrue(ready, "set-up failed")
    }

    private suspend fun expectRefusal(code: String, block: suspend () -> Unit): ApiError {
        try {
            block()
        } catch (e: ApiError) {
            assertEquals(code, e.code, e.message)
            return e
        }
        fail("expected $code")
    }

    @Test fun `01 it starts off, on a server that emails codes`() = runBlocking<Unit> {
        requireServer()
        val (api, _) = newApi()
        assertTrue(api.login(username, PASSWORD).success)
        val overview = api.twoFactor()
        assertTrue(overview.available, "the server must have SMTP_HOST set")
        assertTrue(overview.canEmail && overview.speaksEmail)
        assertFalse(overview.speaksSms, "an email-only server says nothing of texts")
        assertFalse(overview.enabled)
    }

    @Test fun `02 turning it on takes the password and the new address's code`() = runBlocking<Unit> {
        requireServer()
        val (api, _) = newApi()
        api.login(username, PASSWORD)

        expectRefusal("FORBIDDEN") { api.startTwoFactorChange("email", "not-the-password-1", address) }
        expectRefusal("VALIDATION_FAILED") { api.startTwoFactorChange("email", PASSWORD, "not an address") }

        val stage = api.startTwoFactorChange("email", PASSWORD, address)
        assertEquals("new", stage.stage)
        assertTrue(stage.sent, stage.error?.message ?: "not sent")
        assertEquals(CodeChannel.EMAIL, stage.stageChannel)
        assertEquals(masked(address), stage.shownTo)
        assertFalse(stage.recoveryAllowed, "a new address is proven by its own code only")

        val code = latestCode(address)
        val wrong = expectRefusal("TWO_FACTOR_CODE_INVALID") { api.confirmTwoFactorChange(if (code == "000000") "111111" else "000000") }
        assertEquals(4, wrong.attemptsLeft)

        val done = api.confirmTwoFactorChange(code)
        assertTrue(done.done)
        assertEquals(true, done.enabled)
        assertEquals(10, done.recoveryCodes?.size)
        recoveryCodes = done.recoveryCodes!!

        val overview = api.twoFactor()
        assertEquals(CodeChannel.EMAIL, overview.codeChannel)
        assertEquals(masked(address), overview.shownTo)
        assertTrue(overview.codeReachable)
        assertEquals(10, overview.recoveryCodesLeft)
    }

    @Test fun `03 now the password is only half of signing in`() = runBlocking<Unit> {
        requireServer()
        val (api, client) = newApi()
        val result = api.login(username, PASSWORD)

        assertFalse(result.success)
        val second = assertNotNull(result.twoFactor)
        assertEquals(CodeChannel.EMAIL, second.codeChannel)
        assertEquals(masked(address), second.shownTo)
        assertTrue(second.canSend)
        assertFalse(second.codeSent, "nothing is emailed until the app asks")
        assertTrue(client.csrfToken.isNotEmpty())

        expectRefusal("UNAUTHORIZED") { api.list("/") }
        assertNotNull(api.status().twoFactor)
    }

    @Test fun `04 the emailed code signs in`() = runBlocking<Unit> {
        requireServer()
        val (api, _) = newApi()
        api.login(username, PASSWORD)
        val before = mailsTo(address).size

        val sent = api.sendSignInCode()
        assertTrue(sent.sent)
        assertEquals(masked(address), sent.shownTo)
        assertEquals(before + 1, mailsTo(address).size, "one email for one request")
        val wait = expectRefusal("TWO_FACTOR_RESEND_COOLDOWN") { api.sendSignInCode() }
        assertTrue((wait.retryAfter ?: 0) > 0)

        val code = latestCode(address)
        val result = api.verifySignIn(code)
        assertTrue(result.success)
        assertEquals(username, result.user?.username)
        assertTrue(api.status().authenticated)
        api.list("/")
        signedIn = api

        // Used once, it is gone; and another sign-in has no code of its own yet.
        val again = newApi().first
        again.login(username, PASSWORD)
        expectRefusal("TWO_FACTOR_CODE_NOT_SENT") { again.verifySignIn(code) }
    }

    @Test fun `05 a recovery code signs in once`() = runBlocking<Unit> {
        requireServer()
        val (api, _) = newApi()
        api.login(username, PASSWORD)
        val result = api.verifySignInWithRecoveryCode(recoveryCodes[0].uppercase())
        assertTrue(result.success)
        assertEquals(9, result.recoveryCodesLeft)

        val (other, _) = newApi()
        other.login(username, PASSWORD)
        expectRefusal("TWO_FACTOR_RECOVERY_INVALID") { other.verifySignInWithRecoveryCode(recoveryCodes[0]) }
    }

    @Test fun `06 going back forgets the waiting sign-in`() = runBlocking<Unit> {
        requireServer()
        val (api, _) = newApi()
        api.login(username, PASSWORD)
        api.cancelSignIn()
        expectRefusal("TWO_FACTOR_EXPIRED") { api.sendSignInCode() }
        assertNull(api.status().twoFactor)
    }

    @Test fun `07 just signed in, moving to another address takes only that address's code`() = runBlocking<Unit> {
        requireServer()
        val api = signedIn ?: fail("test 04 did not sign in")
        val stage = api.startTwoFactorChange("email", PASSWORD, moved)
        assertEquals("new", stage.stage)
        assertEquals(masked(moved), stage.shownTo)

        val done = api.confirmTwoFactorChange(latestCode(moved))
        assertTrue(done.done)
        assertEquals(true, done.enabled)
        assertNull(done.recoveryCodes, "moving keeps the recovery codes")
        assertEquals(masked(moved), api.twoFactor().shownTo)
        // The old address is told.
        assertTrue(mailsTo(address).last().contains("now go to another address"))
    }

    @Test fun `08 turning it off takes the current address's code`() = runBlocking<Unit> {
        requireServer()
        val api = signedIn ?: fail("test 04 did not sign in")
        val stage = api.startTwoFactorChange("disable", PASSWORD)
        assertEquals("current", stage.stage)
        assertTrue(stage.recoveryAllowed)
        assertTrue(stage.sent)
        assertEquals(CodeChannel.EMAIL, stage.stageChannel)

        val done = api.confirmTwoFactorChange(latestCode(moved))
        assertTrue(done.done)
        assertEquals(false, done.enabled)
        assertFalse(api.twoFactor().enabled)

        val (fresh, _) = newApi()
        assertTrue(fresh.login(username, PASSWORD).success, "the password alone signs in again")
    }
}
