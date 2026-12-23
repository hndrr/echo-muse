package dev.hndr.echomuse.ui

/** Firebase is present only in the owner's builds. No UI is opened by a background check. */
internal interface UpdateSource {
    fun signedIn(): Boolean
    fun signIn(done: (Boolean) -> Unit)
    fun check(done: (UpdateResult) -> Unit)
    fun install(done: (Boolean) -> Unit)
}

internal sealed interface UpdateResult {
    data object Current : UpdateResult
    data object SignIn : UpdateResult
    data object Unavailable : UpdateResult
    data class Available(val version: String, val code: Long) : UpdateResult
}

internal class UpdateCheck(private val source: UpdateSource, private val current: Long) {
    var available: UpdateResult.Available? = null
        private set
    private var nextCheck = 0L
    private var checking = false
    private var manual: ((UpdateResult) -> Unit)? = null

    fun check(now: Long, onResult: ((UpdateResult) -> Unit)? = null) {
        if (onResult != null) manual = onResult
        if (checking || (manual == null && now < nextCheck)) return
        checking = true
        fun finish(result: UpdateResult) {
            checking = false
            nextCheck = now + 15 * 60_000L
            val effective = if (result is UpdateResult.Available && result.code <= current) {
                UpdateResult.Current
            } else result
            if (effective != UpdateResult.Unavailable) available = effective as? UpdateResult.Available
            val callback = manual
            manual = null
            callback?.invoke(effective)
        }
        if (source.signedIn()) source.check(::finish) else finish(UpdateResult.SignIn)
    }

    fun cancelPrompt() {
        manual = null
    }
}
