package org.logdroid.app

import androidx.annotation.StringRes

internal class LogError(@StringRes val resource: Int) : IllegalStateException()

internal fun checkLog(condition: Boolean, @StringRes message: Int) {
    if (!condition) throw LogError(message)
}
