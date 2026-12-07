package nl.tippie.cloudhub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import nl.tippie.cloudhub.net.CodeChannel
import nl.tippie.cloudhub.net.CodeSent
import nl.tippie.cloudhub.net.LoginResult
import nl.tippie.cloudhub.net.SecondStep
import nl.tippie.cloudhub.net.TwoFactorOverview
import nl.tippie.cloudhub.net.TwoFactorStage
import nl.tippie.cloudhub.net.User
import nl.tippie.cloudhub.net.twoFactorStartBody
import nl.tippie.cloudhub.ui.CodeStep
import nl.tippie.cloudhub.ui.SecondStepCalls
import nl.tippie.cloudhub.ui.SignInUiState
import nl.tippie.cloudhub.ui.SignInViewModel
import nl.tippie.cloudhub.ui.TwoFactorAction
import nl.tippie.cloudhub.ui.TwoFactorCalls
import nl.tippie.cloudhub.ui.TwoFactorModel
import nl.tippie.cloudhub.ui.TwoFactorStep
import nl.tippie.cloudhub.ui.TwoFactorText
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Two-step verification by email in the app, beside the text-message codes
 * TwoFactorTest covers. The answers below are what each kind of server
 * really sends -- copied from them, not made up -- so a server that words
 * its answer one way and the app reading it another fails here first.
 * TwoFactorEmailIntegrationTest proves the same calls against a running
 * email server.
 */

/** Read as the app reads every answer: fields it does not know are ignored. */
private val wire = Json { ignoreUnknownKeys = true }

/** Each kind of server's answers, read into one picture. */
class TwoFactorDialectTest {

    @Test
    fun `an email server's sign-in step is a code by email, to a masked address`() {
        val step = wire.decodeFromString<SecondStep>(
            """{"method":"email","emailHint":"k•••@example.com","codeLength":6,"emailAvailable":true,"codeSent":false,"resendIn":0,"expiresIn":null}""")
        assertEquals(CodeChannel.EMAIL, step.codeChannel)
        assertEquals("k•••@example.com", step.shownTo)
        assertTrue(step.canSend)
        assertNull(step.phoneEnding)
    }

    @Test
    fun `an email server that cannot send, or has no address for the account, leaves a recovery code`() {
        val noMail = wire.decodeFromString<SecondStep>("""{"method":"email","emailHint":"k•••@example.com","emailAvailable":false}""")
        assertFalse(noMail.canSend)
        assertEquals(CodeChannel.EMAIL, noMail.codeChannel)
        // On since text-message days, with no address yet.
        val noAddress = wire.decodeFromString<SecondStep>("""{"method":"email","emailHint":null,"emailAvailable":false}""")
        assertFalse(noAddress.canSend)
        assertEquals(CodeChannel.EMAIL, noAddress.codeChannel)
        assertNull(noAddress.shownTo)
    }

    @Test
    fun `a text-message server's step reads as before`() {
        val step = wire.decodeFromString<SecondStep>("""{"method":"sms","phoneEnding":"78","codeLength":6,"smsAvailable":true}""")
        assertEquals(CodeChannel.SMS, step.codeChannel)
        assertEquals("••78", step.shownTo)
        assertTrue(step.canSend)
        assertFalse(wire.decodeFromString<SecondStep>("""{"method":"sms","phoneEnding":"78","smsAvailable":false}""").canSend)
    }

    @Test
    fun `a server that does both names the channel, and smsAvailable means any code`() {
        val email = wire.decodeFromString<SecondStep>(
            """{"method":"email","channel":"email","destination":"k•••@example.com","phoneEnding":null,"codeLength":6,"smsAvailable":true}""")
        assertEquals(CodeChannel.EMAIL, email.codeChannel)
        assertEquals("k•••@example.com", email.shownTo)
        assertTrue(email.canSend)
        val text = wire.decodeFromString<SecondStep>(
            """{"method":"sms","channel":"sms","destination":"••78","phoneEnding":"78","smsAvailable":false}""")
        assertEquals(CodeChannel.SMS, text.codeChannel)
        assertFalse(text.canSend)
    }

    @Test
    fun `an email server's settings say email, and nothing of texts`() {
        val on = wire.decodeFromString<TwoFactorOverview>(
            """{"available":true,"schemaReady":true,"emailAvailable":true,"enabled":true,"emailHint":"k•••@example.com",
               "enabledAt":"2026-11-29T12:00:00+00:00","recoveryCodesLeft":10,"codeLength":6}""")
        assertEquals(CodeChannel.EMAIL, on.codeChannel)
        assertEquals("k•••@example.com", on.shownTo)
        assertTrue(on.canEmail && on.speaksEmail && on.codeReachable)
        assertFalse(on.canText || on.speaksSms)

        val legacy = wire.decodeFromString<TwoFactorOverview>(
            """{"available":true,"schemaReady":true,"emailAvailable":true,"enabled":true,"emailHint":null,"recoveryCodesLeft":2}""")
        assertNull(legacy.codeChannel, "on, with nowhere to send a code")
        assertFalse(legacy.codeReachable)

        val noMail = wire.decodeFromString<TwoFactorOverview>("""{"available":false,"schemaReady":true,"emailAvailable":false,"enabled":false}""")
        assertTrue(noMail.speaksEmail)
        assertFalse(noMail.canEmail)
        assertNull(noMail.codeChannel)
    }

    @Test
    fun `a text-message server's settings, and a server that does both`() {
        val sms = wire.decodeFromString<TwoFactorOverview>(
            """{"available":true,"schemaReady":true,"smsAvailable":true,"enabled":true,"phoneEnding":"78","recoveryCodesLeft":10}""")
        assertEquals(CodeChannel.SMS, sms.codeChannel)
        assertTrue(sms.canText && sms.codeReachable)
        assertFalse(sms.speaksEmail)

        val both = wire.decodeFromString<TwoFactorOverview>(
            """{"available":true,"schemaReady":true,"smsAvailable":false,"emailAvailable":true,"enabled":true,"codeAvailable":true,
               "channel":"email","destination":"k•••@example.com","phoneEnding":null,"recoveryCodesLeft":9}""")
        assertEquals(CodeChannel.EMAIL, both.codeChannel)
        assertTrue(both.codeReachable)
        assertTrue(both.speaksSms && both.speaksEmail)
        assertFalse(both.canText)
    }

    @Test
    fun `a change's stage, and a sent code, say where the code went`() {
        val stage = wire.decodeFromString<TwoFactorStage>(
            """{"action":"email","stage":"new","emailHint":"n•••@example.org","codeLength":6,"recoveryAllowed":false,"sent":true,"resendIn":60,"expiresIn":300}""")
        assertEquals(CodeChannel.EMAIL, stage.stageChannel)
        assertEquals("n•••@example.org", stage.shownTo)
        val done = wire.decodeFromString<TwoFactorStage>(
            """{"done":true,"enabled":true,"emailHint":"n•••@example.org","recoveryCodes":null,"recoveryCodesLeft":10}""")
        assertEquals("n•••@example.org", done.shownTo)
        val sent = wire.decodeFromString<CodeSent>("""{"sent":true,"emailHint":"k•••@example.com","expiresIn":300,"resendIn":60,"codeLength":6}""")
        assertEquals("k•••@example.com", sent.shownTo)
        // A stage for an account with no address yet says nothing of a channel.
        assertNull(wire.decodeFromString<TwoFactorStage>("""{"action":"disable","stage":"current","emailHint":null}""").stageChannel)
    }

    @Test
    fun `a change is sent the names every server reads, and a way only for a recovery code`() {
        assertEquals(mapOf("action" to "email", "currentPassword" to "pw", "email" to "n@example.org"),
            twoFactorStartBody("email", "pw", "n@example.org", useRecoveryCode = false))
        assertEquals(mapOf("action" to "phone", "currentPassword" to "pw", "phone" to "+31612345678"),
            twoFactorStartBody("phone", "pw", "+31612345678", useRecoveryCode = false))
        assertEquals(mapOf("action" to "disable", "currentPassword" to "pw", "method" to "recovery"),
            twoFactorStartBody("disable", "pw", null, useRecoveryCode = true))
    }
}

/** A server for the code step, scripted per test, answering as an email server does. */
private class EmailSecondStep : SecondStepCalls {
    var sends = 0
    var verified = mutableListOf<String>()
    var send: suspend () -> CodeSent = { CodeSent(sent = true, emailHint = "k•••@example.com", expiresIn = 300, resendIn = 60) }
    var verifyRecovery: suspend (String) -> LoginResult = { LoginResult(success = true, recoveryCodesLeft = 9) }

    override suspend fun send(): CodeSent { sends++; return send.invoke() }
    override suspend fun verify(code: String): LoginResult { verified += code; return LoginResult(success = true, user = User(1, "alice", "editor")) }
    override suspend fun verifyRecoveryCode(code: String): LoginResult = verifyRecovery.invoke(code)
    override suspend fun cancel() {}
}

class EmailSignInTest {

    private val dispatcher = StandardTestDispatcher()
    private var now = 1_000_000L

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun signedInToCode(fake: EmailSecondStep, step: SecondStep): SignInViewModel {
        val model = SignInViewModel({ _, _ -> LoginResult(success = false, csrfToken = "t", twoFactor = step) },
            io = dispatcher, secondStep = fake, clock = { now })
        model.submit("alice", "right-password")
        dispatcher.scheduler.advanceUntilIdle()
        return model
    }

    private fun SignInViewModel.step(): CodeStep = assertIs<SignInUiState.Code>(state.value).step

    private val byEmail = SecondStep(method = "email", emailHint = "k•••@example.com", emailAvailable = true)

    @Test
    fun `the code step asks for the emailed code, at the masked address, and sends it`() = runTest(dispatcher) {
        val fake = EmailSecondStep()
        val step = signedInToCode(fake, byEmail).step()
        assertEquals(1, fake.sends)
        assertEquals(CodeChannel.EMAIL, step.channel)
        assertTrue(step.prompt.contains("we sent to k•••@example.com"), step.prompt)
        assertTrue(step.prompt.contains("spam"), step.prompt)
        assertFalse(step.prompt.contains("phone"), step.prompt)
        assertEquals("an emailed code", step.codeKind)
        assertTrue(step.canResend(now + 61_000))
    }

    @Test
    fun `nothing typed asks for the code from the email`() = runTest(dispatcher) {
        val model = signedInToCode(EmailSecondStep(), byEmail)
        model.verify("  ")
        assertEquals("Enter the code from the email.", model.step().error)
    }

    @Test
    fun `an email server that cannot send sends nothing and asks for a recovery code`() = runTest(dispatcher) {
        val fake = EmailSecondStep()
        val step = signedInToCode(fake, byEmail.copy(emailAvailable = false)).step()
        assertEquals(0, fake.sends)
        assertTrue(step.recovery)
        assertFalse(step.canSend)
        assertEquals("This server cannot send email right now. Use one of your recovery codes, or ask your administrator.", step.notice)
    }

    @Test
    fun `an account with no address yet is told to add one after a recovery code`() = runTest(dispatcher) {
        val fake = EmailSecondStep()
        val step = signedInToCode(fake, SecondStep(method = "email", emailHint = null, emailAvailable = false)).step()
        assertEquals(0, fake.sends)
        assertTrue(step.recovery)
        assertTrue(step.notice!!.contains("no address for them yet"), step.notice)
    }

    @Test
    fun `a recovery code signs in, and the notice is about the mailbox`() = runTest(dispatcher) {
        val model = signedInToCode(EmailSecondStep(), byEmail)
        model.switchMethod()
        model.verify("abcd-efgh-jkmn-pqrs")
        dispatcher.scheduler.advanceUntilIdle()
        assertIs<SignInUiState.Success>(model.state.value)
        val notice = model.takeRecoveryNotice()!!
        assertTrue(notice.contains("9 left") && notice.contains("email") && notice.contains("change the address"), notice)
        assertNull(model.takeRecoveryNotice())
    }
}

/** An email server's settings calls, scripted per test. */
private class EmailTwoFactor : TwoFactorCalls {
    var overview = TwoFactorOverview(available = true, schemaReady = true, emailAvailable = true)
    val started = mutableListOf<List<Any?>>()
    val confirmed = mutableListOf<String>()
    var start: suspend () -> TwoFactorStage = {
        TwoFactorStage(action = "email", stage = "new", emailHint = "n•••@example.org", sent = true, resendIn = 60)
    }
    var confirm: suspend (String) -> TwoFactorStage = {
        TwoFactorStage(done = true, enabled = true, emailHint = "n•••@example.org", recoveryCodes = List(10) { i -> "code-$i" }, recoveryCodesLeft = 10)
    }
    var resend: suspend () -> TwoFactorStage = {
        TwoFactorStage(action = "email", stage = "current", emailHint = "k•••@example.com", sent = true, resendIn = 60, recoveryAllowed = true)
    }

    override suspend fun overview() = overview
    override suspend fun start(action: String, password: String, destination: String?, useRecoveryCode: Boolean): TwoFactorStage {
        started += listOf(action, password, destination, useRecoveryCode); return start.invoke()
    }
    override suspend fun resend() = resend.invoke()
    override suspend fun confirm(code: String): TwoFactorStage { confirmed += code; return confirm.invoke(code) }
    override suspend fun confirmRecoveryCode(code: String) = confirm.invoke(code)
    override suspend fun cancel() {}
}

class EmailSettingsTest {

    private val dispatcher = StandardTestDispatcher()
    private var now = 5_000_000L

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun opened(fake: EmailTwoFactor): TwoFactorModel {
        val model = TwoFactorModel(fake, io = dispatcher, clock = { now })
        model.open()
        dispatcher.scheduler.advanceUntilIdle()
        return model
    }

    private val onByEmail = TwoFactorOverview(available = true, schemaReady = true, emailAvailable = true, enabled = true,
        emailHint = "k•••@example.com", recoveryCodesLeft = 10)

    @Test
    fun `turning it on takes an address, the password and the code, and says codes come by email`() = runTest(dispatcher) {
        val fake = EmailTwoFactor()
        val model = opened(fake)
        model.begin(TwoFactorAction.TURN_ON_EMAIL)

        model.submitStart("pw-123456789012", "   ")
        assertTrue(model.state.value.message!!.text.startsWith("Enter the email address"))
        model.submitStart("pw-123456789012", "not-an-address")
        assertTrue(model.state.value.message!!.isError)
        assertTrue(fake.started.isEmpty(), "nothing is sent for an address that cannot be one")

        model.submitStart("pw-123456789012", " Name@Example.org ")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf<Any?>("email", "pw-123456789012", "Name@Example.org", false), fake.started.single())
        val code = assertIs<TwoFactorStep.Code>(model.state.value.step)
        assertEquals(CodeChannel.EMAIL, code.channel)
        assertTrue(code.prompt.contains("we sent to n•••@example.org") && code.prompt.contains("spam"), code.prompt)
        assertEquals("Code from the email", code.codeLabel)

        model.confirm("123456")
        dispatcher.scheduler.advanceUntilIdle()
        assertIs<TwoFactorStep.Codes>(model.state.value.step)
        assertEquals("Two-step verification is on. Signing in will now ask for a code sent to your email.", model.state.value.message?.text)
    }

    @Test
    fun `moving to a new address proves the current one, then the new one`() = runTest(dispatcher) {
        val fake = EmailTwoFactor().apply {
            overview = onByEmail
            start = { TwoFactorStage(action = "email", stage = "current", emailHint = "k•••@example.com", sent = true, resendIn = 60, recoveryAllowed = true) }
            confirm = { TwoFactorStage(done = false, action = "email", stage = "new", emailHint = "n•••@example.org", sent = true, resendIn = 60) }
        }
        val model = opened(fake)
        model.begin(TwoFactorAction.CHANGE_EMAIL)
        model.submitStart("pw-123456789012", "new@example.org")
        dispatcher.scheduler.advanceUntilIdle()
        val current = assertIs<TwoFactorStep.Code>(model.state.value.step)
        assertEquals("Enter the code we sent to your current address, k•••@example.com.", current.prompt)
        assertTrue(current.stage.recoveryAllowed)

        model.confirm("111111")
        dispatcher.scheduler.advanceUntilIdle()
        val next = assertIs<TwoFactorStep.Code>(model.state.value.step)
        assertEquals("new", next.stage.stage)
        assertEquals(CodeChannel.EMAIL, next.channel)
        assertEquals("Thanks. Now enter the code we sent to your new address, n•••@example.org.", model.state.value.message?.text)

        fake.confirm = { TwoFactorStage(done = true, enabled = true, emailHint = "n•••@example.org", recoveryCodesLeft = 10) }
        model.confirm("222222")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(TwoFactorStep.Summary, model.state.value.step)
        assertEquals("Done. Codes now go to n•••@example.org.", model.state.value.message?.text)
    }

    @Test
    fun `a new code says which address it went to`() = runTest(dispatcher) {
        val fake = EmailTwoFactor().apply {
            overview = onByEmail
            start = { TwoFactorStage(action = "disable", stage = "current", emailHint = "k•••@example.com", sent = true, resendIn = 60, recoveryAllowed = true) }
        }
        val model = opened(fake)
        model.begin(TwoFactorAction.TURN_OFF)
        model.submitStart("pw-123456789012", "")
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(fake.started.single()[2], "turning it off sends no address")
        now += 61_000
        model.resend()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("A new code is on its way to k•••@example.com.", model.state.value.message?.text)
    }

    @Test
    fun `with the mailbox out of reach, a recovery code stands in and nothing is emailed`() = runTest(dispatcher) {
        val fake = EmailTwoFactor().apply {
            overview = onByEmail
            start = { TwoFactorStage(action = "disable", stage = "current", emailHint = "k•••@example.com", sent = false, recoveryAllowed = true) }
        }
        val model = opened(fake)
        model.begin(TwoFactorAction.TURN_OFF)
        model.submitStart("pw-123456789012", "", useRecoveryCode = true)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(true, fake.started.single()[3])
        val step = assertIs<TwoFactorStep.Code>(model.state.value.step)
        assertTrue(step.recovery)
        assertEquals("Enter one of your recovery codes in place of a code from your current email address.", step.prompt)
        assertEquals("an emailed code", step.codeKind)
    }

    @Test
    fun `an account on with no address yet adds one, and its code step speaks of email`() = runTest(dispatcher) {
        val legacy = TwoFactorOverview(available = true, schemaReady = true, emailAvailable = true, enabled = true, recoveryCodesLeft = 2)
        assertTrue(TwoFactorText.summary(legacy).contains("no email address to send it to yet"), TwoFactorText.summary(legacy))
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.CHANGE_EMAIL, legacy).contains("a recovery code is asked for first"))
        assertEquals("Use a recovery code", TwoFactorText.recoveryLink(legacy))

        // Turning it off with no address: the server says so in the answer,
        // and the step is still about email, not a phone.
        val fake = EmailTwoFactor().apply {
            overview = legacy
            start = {
                TwoFactorStage(action = "disable", stage = "current", emailHint = null, sent = false, recoveryAllowed = true,
                    error = nl.tippie.cloudhub.net.StageProblem("TWO_FACTOR_NO_EMAIL", "No address for codes yet.", 0))
            }
        }
        val model = opened(fake)
        model.begin(TwoFactorAction.TURN_OFF)
        model.submitStart("pw-123456789012", "")
        dispatcher.scheduler.advanceUntilIdle()
        val step = assertIs<TwoFactorStep.Code>(model.state.value.step)
        assertEquals(CodeChannel.EMAIL, step.channel)
        assertEquals("No address for codes yet.", model.state.value.message?.text)
    }
}

/** The words, for each kind of server. */
class TwoFactorEmailTextTest {

    private val emailOff = TwoFactorOverview(available = true, schemaReady = true, emailAvailable = true)
    private val emailOn = emailOff.copy(enabled = true, emailHint = "k•••@example.com", recoveryCodesLeft = 10)

    @Test
    fun `an email server's status and footer speak of email only`() {
        assertEquals("Code by email", TwoFactorText.title(emailOff))
        assertEquals("Off. Turn it on to be asked, after your password, for a code sent to your email.", TwoFactorText.summary(emailOff))
        assertEquals("Signing in asks for a code sent to k•••@example.com. 10 recovery codes left.", TwoFactorText.summary(emailOn))
        assertTrue(TwoFactorText.footer(emailOn).startsWith("Codes come by email."))
        assertFalse(TwoFactorText.footer(emailOff).contains("text message"))
        assertEquals("No access to your email? Use a recovery code", TwoFactorText.recoveryLink(emailOn))
    }

    @Test
    fun `when email cannot be sent, the summary says so`() {
        val noMail = TwoFactorOverview(available = false, schemaReady = true, emailAvailable = false)
        assertEquals("Not available: no mail server is set up on this server. An administrator can configure one.", TwoFactorText.summary(noMail))
        val onButDown = emailOn.copy(emailAvailable = false)
        assertTrue(TwoFactorText.summary(onButDown).contains("cannot send email right now"), TwoFactorText.summary(onButDown))
    }

    @Test
    fun `the start forms say what will be emailed where`() {
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.TURN_ON_EMAIL, emailOff).contains("email a code to that address"))
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.TURN_OFF, emailOn).contains("email a code to k•••@example.com"))
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.NEW_RECOVERY_CODES, emailOn).contains("k•••@example.com"))
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.CHANGE_EMAIL, emailOn).contains("first to your current one"))
    }

    @Test
    fun `recovery codes are about the mailbox, in the note and over the list`() {
        val note = TwoFactorText.codesNote(listOf("abcd-efgh-jkmn-pqrs"), "alice", "cloud.example.com", CodeChannel.EMAIL)
        assertTrue(note.contains("in place of an emailed code") && note.contains("abcd-efgh-jkmn-pqrs"), note)
        assertTrue(TwoFactorText.recoveryHelp(CodeChannel.EMAIL).contains("lose access to your email"))
    }

    @Test
    fun `a server that does both offers both, and says how to move between them`() {
        val both = TwoFactorOverview(available = true, schemaReady = true, emailAvailable = true, smsAvailable = true)
        assertEquals("Code by email or text message", TwoFactorText.title(both))
        assertTrue(TwoFactorText.summary(both).contains("by email or by text message"))
        val textedNow = both.copy(enabled = true, channel = "sms", destination = "••78", phoneEnding = "78", codeAvailable = true)
        assertEquals("Code by text message", TwoFactorText.title(textedNow))
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.CHANGE_EMAIL, textedNow).contains("first text one to your phone"))
        val emailedNow = both.copy(enabled = true, channel = "email", destination = "k•••@example.com", codeAvailable = true)
        assertTrue(TwoFactorText.startIntro(TwoFactorAction.CHANGE_PHONE, emailedNow).contains("first email one to your current address"))
        val neither = TwoFactorOverview(available = false, schemaReady = true, emailAvailable = false, smsAvailable = false)
        assertTrue(TwoFactorText.summary(neither).contains("no mail server or text-message service"))
    }

    @Test
    fun `a text-message server's words are unchanged`() {
        val sms = TwoFactorOverview(available = true, schemaReady = true, smsAvailable = true)
        assertEquals("Code by text message", TwoFactorText.title(sms))
        assertEquals("Off. Turn it on to be asked, after your password, for a code texted to your phone.", TwoFactorText.summary(sms))
        assertEquals("Not available: no text-message service is set up on this server. An administrator can configure one.",
            TwoFactorText.summary(sms.copy(available = false, smsAvailable = false)))
        assertTrue(TwoFactorText.footer(sms.copy(enabled = true, phoneEnding = "78")).startsWith("Codes come by text message."))
    }
}
