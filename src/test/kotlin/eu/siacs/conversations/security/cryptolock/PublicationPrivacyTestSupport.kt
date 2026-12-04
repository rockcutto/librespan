package eu.siacs.conversations.security.cryptolock

/** Java test bridge to the normal publication privacy restoration transition. */
object PublicationPrivacyTestSupport {
    @JvmStatic
    fun restoreIfSuspended() {
        val runtime = SecureContentCryptoSessionRuntimeV1
        if (!runtime.permitsPublicationGeneration(runtime.presentationGeneration())) {
            runtime.onPublicationPrivacyRestored()
        }
    }
}
