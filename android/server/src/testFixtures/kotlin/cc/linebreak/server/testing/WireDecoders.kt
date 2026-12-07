package cc.linebreak.server.testing

import cc.linebreak.server.LiNEBREAKServerEvent

/**
 * `:server`'s internal wire decoders for other modules' tests. The decoders stay `internal` to
 * `:server`; only tests reach them, through here.
 */
object WireDecoders {
    /** One `/run/messages` page body, oldest message first. */

    /** One SSE `data:` payload: null for a frame the app ignores. */
    fun decodeStreamFrame(text: String): LiNEBREAKServerEvent? = cc.linebreak.server.live.decodeStreamFrame(text)
}
