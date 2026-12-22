package tv.j1r0x.app.data.provider.rezka

data class RezkaConfig(
    val baseUrl: String,
    val apiKey: String?,
    val enabled: Boolean,
    val priority: Int = DEFAULT_PRIORITY,
) {
    /** No adapter call is allowed until both the feature and base URL are set. */
    val effectiveEnabled: Boolean
        get() = enabled && baseUrl.isNotBlank()

    val isApiKeyConfigured: Boolean
        get() = !apiKey.isNullOrBlank()

    /** Deliberately excludes the secret value from logs and debugger output. */
    override fun toString(): String =
        "RezkaConfig(baseUrlConfigured=${baseUrl.isNotBlank()}, apiKeyConfigured=$isApiKeyConfigured, " +
            "enabled=$enabled, effectiveEnabled=$effectiveEnabled, priority=$priority)"

    companion object {
        const val DEFAULT_PRIORITY = 20


    }
}
