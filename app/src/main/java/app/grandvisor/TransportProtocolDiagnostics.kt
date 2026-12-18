package app.grandvisor

/** Sanitized observations only; requested protocol is never treated as negotiated. */
internal object TransportProtocolDiagnostics {
    enum class Outcome {
        H3_NEGOTIATED,
        H2_NEGOTIATED,
        H2_FALLBACK,
        H1_NEGOTIATED,
        H1_FALLBACK,
        NO_ADVERTISEMENT,
        NO_RESPONSE_HEADERS,
        PROVIDER_DECLINED,
        UNSUPPORTED_OR_UNCONFIRMED
    }

    fun classify(
        actualProtocol: String?,
        h3Advertised: Boolean,
        responseHeadersSeen: Boolean,
        requestedH3: Boolean,
        failureKind: String?
    ): Outcome {
        val rawProtocol = actualProtocol.orEmpty().lowercase()
        val protocol = PlanVTransportSchedule.actual(rawProtocol)
        if (protocol == "h3") return Outcome.H3_NEGOTIATED
        if (protocol == "h2" || protocol == "http/2") return if(requestedH3)Outcome.H2_FALLBACK else Outcome.H2_NEGOTIATED
        if(protocol=="http/1.1"||protocol=="http/1.0")return if(requestedH3)Outcome.H1_FALLBACK else Outcome.H1_NEGOTIATED
        if (requestedH3 && failureKind == "H3_PROVIDER_DECLINED")
            return Outcome.PROVIDER_DECLINED
        if (!responseHeadersSeen) return Outcome.NO_RESPONSE_HEADERS
        if (!h3Advertised) return Outcome.NO_ADVERTISEMENT
        return Outcome.UNSUPPORTED_OR_UNCONFIRMED
    }
}
