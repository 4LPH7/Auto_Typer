package com.alph7.autotyper

import android.app.Application

/** Holds the one [TypeController] that the screen and the foreground service share. */
class AutoTyperApp : Application() {
    val controller: TypeController by lazy { TypeController(this) }
}
