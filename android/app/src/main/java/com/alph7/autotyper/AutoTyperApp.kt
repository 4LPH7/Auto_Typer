package com.alph7.autotyper

import android.app.Application
import android.os.Build
import com.alph7.autotyper.data.KeystoreKeyWrapper
import com.alph7.autotyper.data.PairedPcs
import com.alph7.autotyper.data.appDataStore
import com.alph7.autotyper.net.PcLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Holds what the screen and the foreground service share: the one [TypeController], and the one
 * [PcLink] (the PC keeps a single session per phone, so a second link would knock the first off).
 */
class AutoTyperApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val controller: TypeController by lazy { TypeController(this) }
    val pcLink: PcLink by lazy { PcLink(scope, deviceName = Build.MODEL ?: "Android phone") }
    val pairedPcs: PairedPcs by lazy { PairedPcs(appDataStore, KeystoreKeyWrapper()) }
}
