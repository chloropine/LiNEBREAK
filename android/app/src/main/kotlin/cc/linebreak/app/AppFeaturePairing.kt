package cc.linebreak.app

import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.sharing.InstallHistory
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.cancellable
import cc.linebreak.core.strings.localized
import cc.linebreak.feature.drawer.HomeFeature
import cc.linebreak.feature.drawer.notices.AccessibilityAnnouncer
import cc.linebreak.server.LocalNetworkPermission
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKPairingLink
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.friendlyName

/*
 * Everything pairing in one place. Validating a pasted or scanned code, an unsolicited link waiting
 * for confirmation, redeeming it, and where a pairing lands once its computer's sessions load.
 * The install's first computer opens a ready session, another new computer opens the drawer
 * on its sessions, and re-pairing a known one stays put. Every pairing that lands plays the
 * handshake: `success` and, for TalkBack, the computer's name.
 */

enum class PairingArrival {
    /** This install's first computer ever: a new session in its latest project. */
    firstComputer,

    /** A computer no saved server is or shares an address with. */
    newComputer,
    knownComputer,
    ;

    companion object {
        fun of(server: LiNEBREAKServer, saved: List<LiNEBREAKServer>, history: InstallHistory): PairingArrival = when {
            saved.isEmpty() && history != InstallHistory.paired -> firstComputer
            server.isNewComputer(saved) -> newComputer
            else -> knownComputer
        }
    }
}

/**
 * The pairing's Home just loaded. Anything the person asked for on the way in ([asked]: a share,
 * notification or system action) wins over where the pairing would take them; the handshake
 * plays either way, unless [handshake] is false because the onboarding plays its own.
 * The install's first computer opens a ready session in its latest project
 * (`HomeFeature.Action.FirstComputerPaired`); any other new computer opens the drawer.
 */
internal fun landPairing(arrival: PairingArrival?, server: LiNEBREAKServer, asked: Boolean, handshake: Boolean = true): Effect<AppFeature.Action> {
    if (arrival == null) return Effect.none()
    if (handshake) {
        dependency(HapticsClient).play(Haptic.success)
        dependency(AccessibilityAnnouncer).announce(localized(R.string.app_pairing_connected_announcement, server.friendlyName), false)
    }
    if (asked) return Effect.none()
    return when (arrival) {
        PairingArrival.firstComputer -> Effect.send(AppFeature.Action.Home(HomeFeature.Action.FirstComputerPaired))
        PairingArrival.newComputer -> if (server.harnessID == null) {
            Effect.send(AppFeature.Action.Home(HomeFeature.Action.PairedComputerOpened))
        } else {
            Effect.none()
        }
        PairingArrival.knownComputer -> Effect.none()
    }
}

/** A pasted or scanned code, as a target to redeem, or as the reason it isn't one. */
internal fun validatePairing(text: String): Result<LiNEBREAKPairingLink> {
    val link = LiNEBREAKPairingLink.decodeCopied(text)
    if (link == null) {
        // A code with one address the app can't use names it, rather than "isn't a pairing code".
        val unusable = LiNEBREAKPairingLink.unusableAddress(text)
            ?: return Result.failure(LiNEBREAKClientError(invalidPairingCodeMessage))
        return Result.failure(LiNEBREAKClientError(unusableAddressMessage(unusable)))
    }
    // `linebreak pair` reports whatever the service is bound to. If that's only loopback, no
    // amount of retrying will help — say so precisely.
    if (link.isLoopback) return Result.failure(LiNEBREAKClientError(loopbackPairingMessage))
    return Result.success(link.normalizedForRedemption)
}

/**
 * What a failed pairing says beside Paste: a code that isn't a pairing link at all reads as one,
 * not as the long "run linebreak pair" hint.
 */
internal fun pairingProblem(message: String): String =
    if (message == invalidPairingCodeMessage) AppFeature.NOT_A_PAIRING_LINK_MESSAGE else message

/**
 * An unsolicited pairing link (an opened link, a transcript or browser tap) waits for
 * confirmation; one arriving while another waits is ignored.
 */
internal fun requestPairing(text: String, state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    LaunchBloomController.completeColdLaunch()
    val pending = state.pendingPairing
    if (pending != null) {
        val count = state.ignoredPendingPairingCount + 1
        AppLog.app.info { "pairing link ignored while pending id=${pending.id} ignoredCount=$count" }
        return Reduced(state.copy(ignoredPendingPairingCount = count))
    }
    val result = validatePairing(text)
    val link = result.getOrNull()
    if (link == null) {
        dependency(HapticsClient).play(Haptic.error)
        return Reduced(state.copy(pairingError = result.exceptionOrNull()?.message))
    }
    return Reduced(
        state.copy(
            pairingError = null,
            ignoredPendingPairingCount = 0,
            pendingPairing = AppFeature.PendingPairing(
                id = dependency(UuidClient).next().toString(),
                link = link,
                replacedServerNames = link.replacedServers(state.knownServers).map { it.displayName },
            ),
        ),
    )
}

/** The person confirmed the waiting link: leave Home and redeem it. */
internal fun beginPairing(link: LiNEBREAKPairingLink, state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    val next = leaveHome(
        state.copy(
            pendingPairing = null,
            ignoredPendingPairingCount = 0,
            pairingError = null,
            isScanningPairingCode = false,
            isEditingServer = false,
            editingSavedServer = null,
            manualEntryDraft = null,
        ),
    )
    dependency(HapticsClient).play(Haptic.tap)
    return redeem(link, next)
}

/** Exchange a one-time pairing link for a token, then connect normally. */
internal fun redeem(link: LiNEBREAKPairingLink, state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    val normalized = link.normalizedForRedemption
    val generation = state.connectionGeneration + 1
    val attempt = AppFeature.ConnectionAttempt(id = generation, server = normalized.server)
    var recorded = state
    if (state.resonance.isShowing) {
        recorded = state.copy(
            resonance = state.resonance.copy(retryLink = normalized, manualAttempt = false),
            resonanceRetryArrival = null,
        )
    }
    val next = recorded.copy(
        pendingNotification = null,
        connection = AppFeature.State.Connection.Pairing,
        connectionGeneration = generation,
        connectionAttempt = attempt,
    )
    val client = dependency(LiNEBREAKClient)
    val localNetwork = dependency(LocalNetworkPermission)
    return Reduced(
        next,
        Effect.run<AppFeature.Action> { send ->
            if (localNetwork.blocks(normalized.server)) localNetwork.request()
            val result = try {
                Result.success(client.redeemPairing(normalized))
            } catch (error: LiNEBREAKClientError) {
                Result.failure(error)
            }
            send(AppFeature.Action.PairingRedeemed(attempt.id, result))
        }.cancellable(AppFeature.CancelID.Health, cancelInFlight = true),
    )
}

internal val invalidPairingCodeMessage: String
    get() = localized(R.string.app_pairing_invalid_code)

internal fun unusableAddressMessage(unusable: LiNEBREAKPairingLink.UnusableAddress): String =
    localized(R.string.app_pairing_unusable_address, unusable.address, unusable.reason)

internal val loopbackPairingMessage: String
    get() = localized(R.string.app_pairing_loopback)
