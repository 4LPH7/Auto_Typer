package com.alph7.autotyper.update

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo

/** Updates the Play build through Google Play's in-app update screen; Play does the install. */
class StoreUpdater(activity: ComponentActivity) {
    private val manager = AppUpdateManagerFactory.create(activity)
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {}
    private var info: AppUpdateInfo? = null

    init {
        // An update the user started and then left: Play wants it brought back on resume.
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                manager.appUpdateInfo.addOnSuccessListener {
                    if (it.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS) start(it)
                }
            }
        })
    }

    /** "build N" when Play has a newer version, null otherwise (or when not installed from Play). */
    suspend fun check(): String? {
        val latest = try {
            manager.requestAppUpdateInfo()
        } catch (_: Exception) {
            return null
        }
        if (latest.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE) return null
        if (!latest.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)) return null
        info = latest
        return "build ${latest.availableVersionCode()}"
    }

    /** Opens Play's full-screen update; returns a message for the user on failure. */
    @Suppress("RedundantSuspendModifier") // same signature as the GitHub build's updater
    suspend fun install(): String? {
        val latest = info ?: return "No update to install."
        return if (start(latest)) null else "Google Play couldn't start the update."
    }

    private fun start(latest: AppUpdateInfo): Boolean =
        manager.startUpdateFlowForResult(latest, launcher, AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build())
}
