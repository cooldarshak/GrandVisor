package app.grandvisor

/** A short negative hint for one shared PLAY request. Never remembers a URL,
 * credential value or playback result. A standalone PLAY is still mandatory. */
internal class ArchiveOfferHint {
    private class Entry(val content: Long, val channel: Int?, val network: Long,
                        val platform: String, val at: Long, token: String, entitlement: String) {
        val tokenRef = java.lang.ref.WeakReference(token)
        val entitlementRef = java.lang.ref.WeakReference(entitlement)
    }

    private var last: Entry? = null
    fun clear() { last = null }

    fun rememberAfterSuccess(error: Exception, content: Long, channel: Int?, network: Long,
                             platform: String, now: Long, token: String?, entitlement: String?) {
        if (error !is F1TvHttpException || error.status != 404 || error.providerCode != "ACN_1005" ||
            token.isNullOrEmpty() || entitlement.isNullOrEmpty()) return
        last = Entry(content, channel, network, platform, now, token, entitlement)
    }

    fun matches(content: Long, channel: Int?, network: Long, platform: String, now: Long,
                token: String?, entitlement: String?): Boolean {
        val e = last ?: return false
        return token != null && entitlement != null && e.tokenRef.get() === token &&
            e.entitlementRef.get() === entitlement && e.content == content && e.channel == channel &&
            e.network == network && e.platform == platform && now - e.at in 0L until 60_000L
    }
}
