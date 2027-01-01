package io.github.rinceyuan.pilot.data

/** `x-copilot/session` operation `getSessionUsage`: AI credits consumed by the session so far. */
data class SessionCreditsUsage(
    val aiCreditsStatus: String? = null,
    val totalNanoAiu: Double? = null
) {
    /** 1 AIU = 1e9 nano AIU; GitHub surfaces AIU as "AI credits". */
    val credits: Double? get() = totalNanoAiu?.div(1_000_000_000.0)
}

/** `x-copilot/session` operation `getSessionQuota`: the account's premium-request quota snapshot. */
data class PremiumQuota(
    val percentRemaining: Double? = null,
    val remaining: Double? = null,
    val entitlement: Double? = null,
    val unlimited: Boolean = false,
    val overageCount: Double? = null,
    val resetAt: String? = null,
    /** Token-based billing: the quota is AI credits rather than a premium-request count. */
    val tokenBased: Boolean = false
)

/** A turn this client started directly; kept briefly so a credential-binding failure can be resent once. */
/** The model a message was explicitly sent with (the user's pick on this phone). */
data class SentModelChoice(
    val modelId: String,
    val reasoningEffort: String? = null,
    val contextTier: String? = null,
    val providerId: String? = null,
    val autoTier: String? = null
)

data class RetryableSend(
    val sessionUri: String,
    val turnId: String,
    val text: String,
    val attachments: List<PendingImageAttachment>,
    val sentAtMs: Long,
    /** This turn already is the automatic resend; another failure is surfaced instead of retried. */
    val isRetry: Boolean = false,
    /** Resends must keep it: the pin is cleared once the first send went out. */
    val sentModel: SentModelChoice? = null,
    /**
     * Sent as a new turn only to check whether the turn the phone showed as running still runs; if the host
     * refuses, it is resent into that turn as steering (true) or queued (false), as the user chose.
     */
    val asSteering: Boolean? = null
)

data class AutoTierOption(
    /** Tier id sent as the `auto` model's `autoTier` config (e.g. `balance`, `hydrafusion`). */
    val id: String,
    /** Routing family: `auto` or `fusion`. */
    val type: String,
    val displayName: String,
    val description: String = "",
    val enabled: Boolean = true,
    val pickerVisible: Boolean = true,
    val disabledReason: String? = null,
    val statusMessage: String? = null,
    val promoMessage: String? = null,
    val discountPercent: Int? = null,
    val showPromoBanner: Boolean = false
)

/** `x-copilot/session` operation `getAutoTiers`: account-bound tiers the `auto` model can route with. */
data class AutoTiersInfo(
    val defaultTier: String? = null,
    val tiers: List<AutoTierOption> = emptyList()
)

/** Extra `createSession` config resolved via `resolveSessionConfig` (target / branch / image generation). */
data class CreateSessionExtras(
    /** `workspace` (bind the directory) or `worktree` (fresh git worktree). */
    val target: String = "workspace",
    /** Ref from `sessionConfigCompletions` for `checkoutBranch`, e.g. `refs/heads/main`. */
    val checkoutBranch: String? = null,
    val imageGeneration: Boolean = false
)

/** One `sessionConfigCompletions` item. */
data class ConfigCompletionItem(val value: String, val label: String, val description: String = "")

/** Entry of the host terminal catalogue (`root/terminalsChanged`) or a background shell. */
data class TerminalInfo(
    val uri: String,
    val title: String,
    val running: Boolean = true,
    val ownedByClientId: String? = null
)

/** Live view of one subscribed `ahp-terminal:` channel. */
data class TerminalViewState(
    val uri: String? = null,
    val title: String = "",
    val output: String = "",
    val running: Boolean = true,
    val exitCode: Long? = null,
    val claimClientId: String? = null,
    val claimKind: String? = null,
    /** False for pipe-backed shells, which need `\n` (a bare `\r` never ends the line). */
    val isPty: Boolean = true,
    /** This app's AHP client id when the terminal was opened; input is only accepted from the claim owner. */
    val selfClientId: String? = null,
    /** Windows directory to `cd /d` into once a cmd.exe shell starts (the host passes cwd as `\\?\` which cmd rejects). */
    val pendingCmdCwd: String? = null,
    val error: String? = null
) {
    val enterSequence: String get() = if (isPty) "\r" else "\n"
    val canInput: Boolean get() = claimKind == "client" && claimClientId != null && claimClientId == selfClientId
    /** Owned by another client (e.g. a previous install); `terminal/claimed` can move it to us. */
    val canTakeOver: Boolean get() = claimKind == "client" && !canInput && selfClientId != null
}

data class AutomationRunInfo(
    val uri: String,
    val status: String,
    val createdAt: String? = null,
    val completedAt: String? = null,
    val origin: String? = null,
    val primarySession: String? = null
)

data class AutomationInfo(
    val uri: String,
    val title: String,
    val prompt: String = "",
    val enabled: Boolean = true,
    val nextRunAt: String? = null,
    val runCount: Int? = null,
    val triggerSummary: String = "",
    val operations: Set<String> = emptySet(),
    val runs: List<AutomationRunInfo> = emptyList()
)

data class AutomationsState(
    val subscribed: Boolean = false,
    val loading: Boolean = false,
    val entries: List<AutomationInfo> = emptyList(),
    /** The host has no `ahp-automations://` channel (e.g. Copilot CLI 1.0.129 answers -32008). */
    val unsupported: Boolean = false,
    val error: String? = null
)
