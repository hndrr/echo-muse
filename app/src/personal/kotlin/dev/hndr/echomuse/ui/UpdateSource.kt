package dev.hndr.echomuse.ui

import com.google.firebase.appdistribution.FirebaseAppDistribution
import com.google.firebase.appdistribution.FirebaseAppDistributionException
import com.google.firebase.appdistribution.FirebaseAppDistributionException.Status

internal fun updateSource(): UpdateSource = FirebaseUpdates()

private class FirebaseUpdates : UpdateSource {
    private val sdk by lazy { FirebaseAppDistribution.getInstance() }

    override fun signedIn() = sdk.isTesterSignedIn

    override fun signIn(done: (Boolean) -> Unit) {
        sdk.signInTester().addOnCompleteListener { done(it.isSuccessful && signedIn()) }
    }

    override fun check(done: (UpdateResult) -> Unit) {
        sdk.checkForNewRelease().addOnCompleteListener { task ->
            val error = task.exception as? FirebaseAppDistributionException
            val result = when {
                error?.errorCode == Status.AUTHENTICATION_FAILURE -> UpdateResult.SignIn
                !task.isSuccessful -> UpdateResult.Unavailable
                else -> task.result?.let { UpdateResult.Available(it.displayVersion, it.versionCode) }
                    ?: UpdateResult.Current
            }
            done(result)
        }
    }

    override fun install(done: (Boolean) -> Unit) {
        sdk.updateApp().addOnCompleteListener { done(it.isSuccessful) }
    }
}
