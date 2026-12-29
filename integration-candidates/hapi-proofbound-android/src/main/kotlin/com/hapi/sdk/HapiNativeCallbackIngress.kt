package com.hapi.sdk

import android.content.Intent
import android.os.Bundle
import android.net.Uri
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Native-only staging ingress. Claiming is not authentication. The exact-route
 * journal remains responsible for issuer/state/PKCE/proof validation and atomic
 * consumption. Never route the captured URI through Capacitor or a WebView.
 */
object HapiNativeCallbackIngress {
    enum class Outcome { ACCEPTED, REJECTED, UNAVAILABLE }
    class Binding(val coordinator: HapiNativeCallbackJournal.Coordinator, val manager: HapiProofBoundSDK.Manager)

    class Router(
        private val executor: Executor,
        private val resolve: () -> Binding?,
        private val completion: (Outcome) -> Unit = {}
    ) {
        internal fun dispatch(raw: String) {
            try {
                executor.execute {
                    val outcome = try {
                        // Native build-owned admission only. The link cannot choose the binding.
                        val b = resolve()
                        if (b == null) Outcome.UNAVAILABLE else {
                            b.coordinator.accept(raw, b.manager)
                            Outcome.ACCEPTED
                        }
                    } catch (_: Exception) {
                        // Never disclose code/state/token, raw Intent, transport errors or URL.
                        Outcome.REJECTED
                    }
                    completion(outcome)
                }
            } catch (_: RejectedExecutionException) {
                completion(Outcome.UNAVAILABLE)
            }
        }
    }
    /**
     * Lenient claim of the reserved host/path; journal rejects noncanonical URI
     * forms. This also consumes malformed query/encoded path, not a fallback URL.
     */
    @JvmStatic fun isReserved(uri: Uri): Boolean =
        uri.host?.equals("native-id-staging.hapiinc.com", ignoreCase = true) == true &&
            uri.path == "/native/eliteplus/android/callback"

    /**
     * Call before the existing Activity receives its cold or warm Intent.
     * Claimed inbound intents are cleared synchronously before asynchronous token
     * processing (the original URI cannot reach the Capacitor bridge).
     * For unrelated intents, return false and do not mutate anything.
     */
    @JvmStatic fun consume(incoming: Intent?, router: Router?): Boolean {
        if (incoming == null) return false
        val uri = incoming.data ?: return false
        if (!isReserved(uri)) return false
        val browserEvent = incoming.action == Intent.ACTION_VIEW
        val raw = uri.toString()
        incoming.setDataAndType(null, null)
        incoming.clipData = null
        incoming.replaceExtras(Bundle())
        incoming.selector = null
        incoming.action = Intent.ACTION_MAIN
        incoming.categories?.toList()?.forEach { incoming.removeCategory(it) }
        // Wrong-action explicit Intents with a reserved URI are swallowed but cannot exchange.
        if (browserEvent) router?.dispatch(raw)
        return true
    }
}
