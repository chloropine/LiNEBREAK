package cc.linebreak.server.live

import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.strings.localized
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.R
import cc.linebreak.server.LiNEBREAKTransport
import cc.linebreak.server.ServerLinkClient
import cc.linebreak.server.retry.NetworkRetry
import cc.linebreak.server.retry.RequestIdempotency
import cc.linebreak.server.retry.ServerContact
import cc.linebreak.server.retry.TransportFailure
import okhttp3.Request
import java.io.IOException
import java.util.UUID

/**
 * One `GET /api/experimental/media/<hash>` on the transport's uncached `media` pool, through
 * `NetworkRetry`. It lives here because it shares `perform`'s correlation, capabilities and error
 * mapping; `:feature:media`'s `MediaReferenceLoader` owns the caches and coalescing.
 */
object MediaReferenceFetch {
    data class Response(val statusCode: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Response && statusCode == other.statusCode && data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * statusCode + data.contentHashCode()
    }

    /** Enough of a hash to tell logs apart. */
    fun shortHash(hash: String): String = hash.take(12)

    /** Throws [LiNEBREAKClientError]. */
    suspend fun live(server: LiNEBREAKServer, hash: String): Response {
        val path = "/api/experimental/media/$hash"
        val url = dependency(ServerLinkClient).resolve(server).endpoint(path) ?: throw LiNEBREAKClientError(localized(R.string.server_error_invalid_url))
        val contact = server.persistenceID
        val transport = dependency(LiNEBREAKTransport)
        return NetworkRetry.run(
            NetworkRetry.currentPolicy(),
            idempotency = RequestIdempotency.Idempotent,
            label = "GET /api/experimental/media/${shortHash(hash)}",
            reachable = { ServerContact.shared.next(contact) },
        ) {
            // The `media` pool has no cache and OkHttp keeps no cookies, so no header is needed.
            val builder = Request.Builder().url(url).get().header("Accept", "*/*")
            server.authorize(builder)
            applyCapabilities(builder)
            val correlation = NetworkRetry.correlation.current() ?: NetworkRetry.Correlation()
            correlation.identify(builder, UUID.randomUUID().toString().uppercase())
            val response = try {
                transport.media.newCall(builder.build()).awaitResponse()
            } catch (error: IOException) {
                throw transportError(error, TransportFailure.of(error, url, ServerContact.shared))
            }
            val status = response.code
            if (status !in 200..299) throw statusError(status, response.headers["Retry-After"], response.body)
            ServerContact.shared.heard(contact, response.url)
            Response(status, response.body)
        }
    }
}
