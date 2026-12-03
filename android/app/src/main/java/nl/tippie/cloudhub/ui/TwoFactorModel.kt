package nl.tippie.cloudhub.ui

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.tippie.cloudhub.net.ApiError
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.CodeChannel
import nl.tippie.cloudhub.net.TwoFactorOverview
import nl.tippie.cloudhub.net.TwoFactorStage

/**
 * The account's own two-step verification, as Settings shows it: codes by
 * email, by text message, or either -- whatever the server sends (see
 * TwoFactorOverview).
 *
 * Every change is the server's two calls -- start (the current password, and
 * for a new address or number that) and confirm (the code that was sent) --
 * so the screen is a small state machine over [TwoFactorUi.step]. Kept off the
 * screen, as the sign-in rules are, so it can be driven from a test with no
 * server.
 */

/** What a change does. Turning it on and moving it are the same call on the server. */
enum class TwoFactorAction(val wire: String) {
    TURN_ON_EMAIL("email"),
    TURN_ON_TEXT("phone"),
    /** To another address -- or the first one, for an account on with none, or away from texts. */
    CHANGE_EMAIL("email"),
    /** To another number -- or the first one, or away from email. */
    CHANGE_PHONE("phone"),
    NEW_RECOVERY_CODES("recovery"),
    TURN_OFF("disable");

    /** The new address or number this change asks for, if any. */
    val destination: CodeChannel? get() = when (wire) {
        "email" -> CodeChannel.EMAIL
        "phone" -> CodeChannel.SMS
        else -> null
    }
}

sealed interface TwoFactorStep {
    /** The settings as they are, and what can be changed. */
    data object Summary : TwoFactorStep

    /** Asking for the password -- and for a new address or number, that. */
    data class Start(val action: TwoFactorAction) : TwoFactorStep

    /** Waiting for the code the server sent, or for a recovery code. */
    data class Code(
        val action: TwoFactorAction,
        val stage: TwoFactorStage,
        /** How this stage's code goes: to the new address or number, or to the current one. */
        val channel: CodeChannel = CodeChannel.SMS,
        val recovery: Boolean = false,
        val resendAt: Long = 0,
        /** Counts refused codes, so the screen clears the field once for each. */
        val rejected: Int = 0,
    ) : TwoFactorStep {
        fun resendWait(now: Long): Int = if (resendAt <= now) 0 else ((resendAt - now + 999) / 1000).toInt()

        val byEmail: Boolean get() = channel == CodeChannel.EMAIL

        val prompt: String get() = when {
            recovery -> "Enter one of your recovery codes in place of a code from your current ${if (byEmail) "email address" else "phone"}."
            stage.stage == "current" && byEmail -> "Enter the code we sent to your current address, ${stage.shownTo ?: "your email"}."
            stage.stage == "current" -> "Enter the code we sent to your current phone number, ending in ${stage.phoneEnding ?: "••"}."
            byEmail -> "Enter the code we sent to ${stage.shownTo ?: "the new address"}. Not there? Check your spam folder, or the address."
            else -> "Enter the code we sent to the number ending in ${stage.phoneEnding ?: "••"}."
        }

        val codeLabel: String get() = when {
            recovery -> "Recovery code"
            byEmail -> "Code from the email"
            else -> "Code from the text message"
        }

        val codeKind: String get() = if (byEmail) "an emailed code" else "a texted code"
    }

    /** New recovery codes, shown once: the only time the server ever hands them out. */
    data class Codes(val codes: List<String>) : TwoFactorStep
}

data class TwoFactorMessage(val text: String, val isError: Boolean)

data class TwoFactorUi(
    val loading: Boolean = true,
    val overview: TwoFactorOverview? = null,
    val step: TwoFactorStep = TwoFactorStep.Summary,
    /** A request is in flight; buttons wait for it. */
    val busy: Boolean = false,
    val message: TwoFactorMessage? = null,
)

/** The calls the screen makes, so the rules can be tested without a server. */
interface TwoFactorCalls {
    suspend fun overview(): TwoFactorOverview
    suspend fun start(action: String, password: String, destination: String?, useRecoveryCode: Boolean): TwoFactorStage
    suspend fun resend(): TwoFactorStage
    suspend fun confirm(code: String): TwoFactorStage
    suspend fun confirmRecoveryCode(code: String): TwoFactorStage
    suspend fun cancel()
}

class ApiTwoFactorCalls(private val api: CloudHubApi) : TwoFactorCalls {
    override suspend fun overview() = api.twoFactor()
    override suspend fun start(action: String, password: String, destination: String?, useRecoveryCode: Boolean) =
        api.startTwoFactorChange(action, password, destination, useRecoveryCode)
    override suspend fun resend() = api.resendTwoFactorCode()
    override suspend fun confirm(code: String) = api.confirmTwoFactorChange(code)
    override suspend fun confirmRecoveryCode(code: String) = api.confirmTwoFactorChangeWithRecoveryCode(code)
    override suspend fun cancel() { api.cancelTwoFactorChange() }
}

/** Words for the screen, decided without one. */
object TwoFactorText {

    /** The status row's title: how codes come, or would. */
    fun title(o: TwoFactorOverview?): String = when {
        o == null -> "Two-step verification"
        o.codeChannel == CodeChannel.EMAIL -> "Code by email"
        o.codeChannel == CodeChannel.SMS -> "Code by text message"
        o.speaksEmail && !o.speaksSms -> "Code by email"
        o.speaksSms && !o.speaksEmail -> "Code by text message"
        else -> "Code by email or text message"
    }

    /** The line under the On/Off badge. */
    fun summary(o: TwoFactorOverview): String = when {
        o.enabled -> buildString {
            val left = o.recoveryCodesLeft
            when (o.codeChannel) {
                CodeChannel.EMAIL -> append("Signing in asks for a code sent to ${o.shownTo ?: "your email address"}. ")
                CodeChannel.SMS -> append("Signing in asks for a code texted to your phone number ending in ${o.phoneEnding ?: "••"}. ")
                null -> append(
                    if (o.speaksEmail && !o.speaksSms) {
                        "Signing in asks for a code, but there is no email address to send it to yet (codes used to come by text message): add one. "
                    } else {
                        "Signing in asks for a code, but there is nowhere to send it yet: add an address or a number. "
                    }
                )
            }
            append("$left recovery code${if (left == 1) "" else "s"} left.")
            val channel = o.codeChannel
            if (channel != null && !o.codeReachable) {
                append(" This server cannot send ${if (channel == CodeChannel.EMAIL) "email" else "text messages"} right now: " +
                    "sign in with a recovery code until it can.")
            } else if (left <= 2) {
                append(" Create new ones soon.")
            }
        }
        !o.schemaReady -> "Not available yet: the server's database needs updating (php database/migrate.php)."
        !o.available -> "Not available: ${noService(o)} An administrator can configure one."
        o.canEmail && o.canText -> "Off. Turn it on to be asked, after your password, for a code sent by email or by text message."
        o.canEmail -> "Off. Turn it on to be asked, after your password, for a code sent to your email."
        else -> "Off. Turn it on to be asked, after your password, for a code texted to your phone."
    }

    private fun noService(o: TwoFactorOverview): String = when {
        o.speaksEmail && !o.speaksSms -> "no mail server is set up on this server."
        o.speaksSms && !o.speaksEmail -> "no text-message service is set up on this server."
        else -> "no mail server or text-message service is set up on this server."
    }

    /** What the start form explains, per change. */
    fun startIntro(action: TwoFactorAction, o: TwoFactorOverview?): String {
        val current = o?.codeChannel
        val proveCurrent = when (current) {
            CodeChannel.EMAIL -> "We will email a code to ${o?.shownTo ?: "your current address"}"
            CodeChannel.SMS -> "We will text a code to your phone number ending in ${o?.phoneEnding ?: "••"}"
            null -> "There is nowhere to send a code yet, so use a recovery code below"
        }
        return when (action) {
            TwoFactorAction.TURN_ON_EMAIL ->
                "Enter the email address to send codes to, and your password. We will email a code to that address to make sure it is yours."
            TwoFactorAction.TURN_ON_TEXT ->
                "Enter the mobile number to send codes to, and your password. We will text a code to that number to make sure it is yours."
            TwoFactorAction.CHANGE_EMAIL -> when (current) {
                CodeChannel.EMAIL ->
                    "Enter the new email address and your password. We will email a code to the new address, and first to your current one unless you have just used it."
                CodeChannel.SMS ->
                    "Enter the email address to send codes to from now on, and your password. We will email a code to it, and first text one to your phone unless you have just used it."
                null ->
                    "Enter the email address to send codes to, and your password. We will email a code to that address. Unless you have just signed in, a recovery code is asked for first."
            }
            TwoFactorAction.CHANGE_PHONE -> when (current) {
                CodeChannel.SMS ->
                    "Enter your new mobile number and your password. We will text a code to the new number, and first to your current one unless you have just used it."
                CodeChannel.EMAIL ->
                    "Enter the mobile number to send codes to from now on, and your password. We will text a code to it, and first email one to your current address unless you have just used it."
                null ->
                    "Enter the mobile number to send codes to, and your password. We will text a code to that number. Unless you have just signed in, a recovery code is asked for first."
            }
            TwoFactorAction.TURN_OFF -> "Enter your password. $proveCurrent to confirm it is you."
            TwoFactorAction.NEW_RECOVERY_CODES -> "Enter your password. $proveCurrent. Your current recovery codes then stop working."
        }
    }

    /** The link for a mailbox or phone out of reach, under the start form. */
    fun recoveryLink(o: TwoFactorOverview?): String = when (o?.codeChannel) {
        CodeChannel.EMAIL -> "No access to your email? Use a recovery code"
        CodeChannel.SMS -> "No access to your phone? Use a recovery code"
        null -> "Use a recovery code"
    }

    /** What the recovery codes are for, over the list. */
    fun recoveryHelp(channel: CodeChannel?): String = when (channel) {
        CodeChannel.EMAIL -> "If you lose access to your email, each one signs you in once in place of an emailed code. They are not shown again."
        CodeChannel.SMS -> "If you lose your phone, each one signs you in once in place of a texted code. They are not shown again."
        null -> "Each one signs you in once in place of a code. They are not shown again."
    }

    /** The note under the screen: what codes protect against, and what not. */
    fun footer(o: TwoFactorOverview?): String {
        val channel = o?.codeChannel
        val onlyEmail = o != null && o.speaksEmail && !o.speaksSms
        val onlySms = o != null && o.speaksSms && !o.speaksEmail
        val email = channel == CodeChannel.EMAIL || (channel == null && onlyEmail)
        val text = channel == CodeChannel.SMS || (channel == null && onlySms)
        return when {
            email -> "Codes come by email. That protects your account from a stolen password, but not from someone who can " +
                "read your mailbox, so turn on your mail provider's own two-step verification and keep your recovery codes somewhere safe."
            text -> "Codes come by text message. That protects your account from a stolen password, but not from " +
                "someone who takes over your phone number, so keep your recovery codes somewhere safe."
            else -> "A code by email or text message protects your account from a stolen password, but not from someone who " +
                "can read your mailbox or take over your phone number, so keep your recovery codes somewhere safe."
        }
    }

    /** The recovery codes as a note to keep. */
    fun codesNote(codes: List<String>, username: String?, server: String, channel: CodeChannel? = null): String = buildString {
        append("Recovery codes for ${username ?: "your account"} ($server)\n")
        append(when (channel) {
            CodeChannel.EMAIL -> "Each signs you in once in place of an emailed code. Keep them somewhere safe.\n\n"
            CodeChannel.SMS -> "Each signs you in once in place of a texted code. Keep them somewhere safe.\n\n"
            null -> "Each signs you in once in place of a code. Keep them somewhere safe.\n\n"
        })
        codes.forEach { append(it).append('\n') }
    }

    /** Where a code just went, for "A new code is on its way to …". */
    fun where(channel: CodeChannel, stage: TwoFactorStage): String =
        if (channel == CodeChannel.EMAIL) stage.shownTo ?: "your email" else "the number ending in ${stage.phoneEnding ?: "••"}"
}

class TwoFactorModel(
    private val calls: TwoFactorCalls,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Milliseconds, for the resend countdown. */
    val clock: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel() {

    constructor(api: CloudHubApi) : this(ApiTwoFactorCalls(api))

    private val _state = MutableStateFlow(TwoFactorUi())
    val state: StateFlow<TwoFactorUi> = _state.asStateFlow()

    private fun update(change: (TwoFactorUi) -> TwoFactorUi) { _state.value = change(_state.value) }

    /** Arriving on the screen: whatever was half done last time is gone, so start from the settings. */
    fun open() {
        _state.value = TwoFactorUi(loading = true)
        load()
    }

    private fun load(message: TwoFactorMessage? = null) {
        viewModelScope.launch {
            val outcome = runCatching { withContext(io) { calls.overview() } }
            update { ui ->
                outcome.fold(
                    onSuccess = { ui.copy(loading = false, overview = it, message = message ?: ui.message) },
                    onFailure = { e -> ui.copy(loading = false, message = TwoFactorMessage(describe(e), true)) },
                )
            }
        }
    }

    fun begin(action: TwoFactorAction) {
        val ui = _state.value
        if (ui.busy || ui.step != TwoFactorStep.Summary) return
        update { it.copy(step = TwoFactorStep.Start(action), message = null) }
    }

    /**
     * How a stage's code goes. The answer says so on a server that does both,
     * and the masked address or number says so on one that does one; failing
     * that, a new address or number is the action's, and the current one is
     * whatever the account uses now.
     */
    private fun channelFor(action: TwoFactorAction, stage: TwoFactorStage, overview: TwoFactorOverview?): CodeChannel =
        stage.stageChannel
            ?: (if (stage.stage == "new") action.destination else overview?.codeChannel)
            ?: action.destination
            ?: (if (overview != null && overview.speaksEmail && !overview.speaksSms) CodeChannel.EMAIL else CodeChannel.SMS)

    /**
     * The password, and for a new address or number that. With
     * [useRecoveryCode] the current address or phone will be answered with a
     * recovery code, and nothing is sent to it -- the way through for someone
     * whose mailbox or phone is out of reach.
     */
    fun submitStart(password: String, destination: String, useRecoveryCode: Boolean = false) {
        val ui = _state.value
        val start = ui.step as? TwoFactorStep.Start ?: return
        if (ui.busy) return
        val wants = start.action.destination
        val value = destination.trim()
        when {
            wants == CodeChannel.EMAIL && !value.contains('@') ->
                return update { it.copy(message = TwoFactorMessage("Enter the email address to send codes to, such as name@example.com.", true)) }
            wants == CodeChannel.SMS && value.isEmpty() ->
                return update { it.copy(message = TwoFactorMessage("Enter your mobile number, starting with + and the country code.", true)) }
            password.isEmpty() ->
                return update { it.copy(message = TwoFactorMessage("Enter your current password.", true)) }
        }
        update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(io) {
                    calls.start(start.action.wire, password, if (wants != null) value else null, useRecoveryCode)
                }
            }
            val now = clock()
            update { current ->
                if (current.step != start) return@update current.copy(busy = false)
                outcome.fold(
                    onSuccess = { stage ->
                        current.copy(
                            busy = false,
                            step = TwoFactorStep.Code(
                                action = start.action,
                                stage = stage,
                                channel = channelFor(start.action, stage, current.overview),
                                recovery = useRecoveryCode && stage.recoveryAllowed,
                                resendAt = now + 1000L * (if (stage.sent) stage.resendIn else stage.error?.retryAfter ?: 0),
                            ),
                            message = stage.error?.let { TwoFactorMessage(it.message, true) },
                        )
                    },
                    onFailure = { e -> current.copy(busy = false, message = TwoFactorMessage(describe(e), true)) },
                )
            }
        }
    }

    fun resend() {
        val ui = _state.value
        val code = ui.step as? TwoFactorStep.Code ?: return
        if (ui.busy || code.recovery || code.resendWait(clock()) > 0) return
        update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val outcome = runCatching { withContext(io) { calls.resend() } }
            val now = clock()
            update { current ->
                val step = current.step as? TwoFactorStep.Code ?: return@update current.copy(busy = false)
                outcome.fold(
                    onSuccess = { stage ->
                        current.copy(
                            busy = false,
                            step = step.copy(stage = stage, resendAt = now + stage.resendIn * 1000L),
                            message = TwoFactorMessage("A new code is on its way to ${TwoFactorText.where(step.channel, stage)}.", false),
                        )
                    },
                    onFailure = { e ->
                        if (e is ApiError && e.code == NO_PENDING_CHANGE) {
                            current.copy(busy = false, step = TwoFactorStep.Summary, message = TwoFactorMessage(describe(e), true))
                        } else {
                            current.copy(
                                busy = false,
                                step = step.copy(resendAt = now + 1000L * ((e as? ApiError)?.retryAfter ?: 0)),
                                message = TwoFactorMessage(describe(e), true),
                            )
                        }
                    },
                )
            }
        }
    }

    fun confirm(typed: String) {
        val ui = _state.value
        val step = ui.step as? TwoFactorStep.Code ?: return
        if (ui.busy) return
        val value = CodeInput.clean(typed.trim(), step.recovery, step.stage.codeLength)
        if (value.isBlank()) {
            return update { it.copy(message = TwoFactorMessage(
                when {
                    step.recovery -> "Enter a recovery code."
                    step.byEmail -> "Enter the code from the email."
                    else -> "Enter the code from the text message."
                }, true)) }
        }
        val wasOn = ui.overview?.enabled == true
        update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(io) { if (step.recovery) calls.confirmRecoveryCode(value) else calls.confirm(value) }
            }
            val now = clock()
            val answer = outcome.getOrNull()
            update { current ->
                if (current.step !is TwoFactorStep.Code) return@update current.copy(busy = false)
                outcome.fold(
                    onSuccess = { stage ->
                        // Where codes go once this change is done: the new
                        // address or number for a move, else as they did.
                        val after = stage.stageChannel ?: step.action.destination ?: step.channel
                        when {
                            // The current address or phone is proven; now the new one's own code.
                            !stage.done -> {
                                val channel = channelFor(step.action, stage, current.overview)
                                current.copy(
                                    busy = false,
                                    step = TwoFactorStep.Code(
                                        action = step.action,
                                        stage = stage,
                                        channel = channel,
                                        resendAt = now + 1000L * (if (stage.sent) stage.resendIn else stage.error?.retryAfter ?: 0),
                                    ),
                                    message = stage.error?.let { TwoFactorMessage(it.message, true) }
                                        ?: TwoFactorMessage(
                                            if (channel == CodeChannel.EMAIL) "Thanks. Now enter the code we sent to your new address, ${stage.shownTo ?: "the new address"}."
                                            else "Thanks. Now enter the code we sent to your new number ending in ${stage.phoneEnding ?: "••"}.",
                                            false,
                                        ),
                                )
                            }
                            stage.recoveryCodes != null -> current.copy(
                                busy = false,
                                step = TwoFactorStep.Codes(stage.recoveryCodes),
                                message = TwoFactorMessage(
                                    when {
                                        wasOn -> "New recovery codes are ready. The old ones no longer work."
                                        after == CodeChannel.EMAIL -> "Two-step verification is on. Signing in will now ask for a code sent to your email."
                                        else -> "Two-step verification is on. Signing in will now ask for a code texted to your phone."
                                    },
                                    false,
                                ),
                            )
                            else -> current.copy(
                                busy = false,
                                step = TwoFactorStep.Summary,
                                message = TwoFactorMessage(
                                    when {
                                        stage.enabled != true -> "Two-step verification is off. Signing in takes your password only."
                                        after == CodeChannel.EMAIL -> "Done. Codes now go to ${stage.shownTo ?: "your new address"}."
                                        else -> "Done. Codes now go to your phone number ending in ${stage.phoneEnding ?: "••"}."
                                    },
                                    false,
                                ),
                            )
                        }
                    },
                    onFailure = { e ->
                        if (e is ApiError && e.code == NO_PENDING_CHANGE) {
                            current.copy(busy = false, step = TwoFactorStep.Summary, message = TwoFactorMessage(describe(e), true))
                        } else {
                            current.copy(
                                busy = false,
                                step = step.copy(rejected = step.rejected + if (e is ApiError) 1 else 0),
                                message = TwoFactorMessage(describe(e), true),
                            )
                        }
                    },
                )
            }
            if (answer?.done == true) load(_state.value.message)
        }
    }

    /** Between the code that was sent and a recovery code, where the server allows one. */
    fun switchMethod() {
        val ui = _state.value
        val step = ui.step as? TwoFactorStep.Code ?: return
        if (ui.busy || !step.stage.recoveryAllowed) return
        update { it.copy(step = step.copy(recovery = !step.recovery), message = null) }
    }

    /**
     * Leave a change half done. The server forgets it too, so a code already
     * sent stops working -- best effort, since it lapses on its own as well.
     */
    fun cancel() {
        val step = _state.value.step
        if (step is TwoFactorStep.Code) viewModelScope.launch { runCatching { withContext(io) { calls.cancel() } } }
        if (step is TwoFactorStep.Start || step is TwoFactorStep.Code) {
            update { it.copy(step = TwoFactorStep.Summary, busy = false, message = null) }
        }
    }

    /** The recovery codes were kept; they are not shown again. */
    fun codesSaved() {
        if (_state.value.step is TwoFactorStep.Codes) update { it.copy(step = TwoFactorStep.Summary, message = null) }
    }

    private fun describe(e: Throwable): String = when (e) {
        is ApiError -> e.message ?: "That did not work."
        else -> "Could not reach the server."
    }

    private companion object {
        const val NO_PENDING_CHANGE = "TWO_FACTOR_NO_PENDING_CHANGE"
    }
}
