package cc.linebreak.feature.session.sheet

import cc.linebreak.feature.session.R
import cc.linebreak.core.strings.localized
import cc.linebreak.server.LiNEBREAKClientError
import kotlinx.coroutines.CancellationException

/** Runs [block], returning the client error it threw, or null. */
internal suspend fun clientError(block: suspend () -> Unit): LiNEBREAKClientError? = try {
    block()
    null
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (error: Exception) {
    error.asClientError()
}

/** [clientError] for a call with a value. */
internal suspend fun <T> clientResult(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (error: Exception) {
    Result.failure(error.asClientError())
}

internal fun Throwable.asClientError(): LiNEBREAKClientError =
    this as? LiNEBREAKClientError ?: LiNEBREAKClientError(message ?: localized(R.string.session_something_went_wrong_sentence))
