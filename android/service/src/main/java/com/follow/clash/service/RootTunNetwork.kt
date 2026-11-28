package com.follow.clash.service

import android.content.Context
import com.follow.clash.service.takeover.RootTunHelper

object RootTunNetwork {
    /** Removes the rules and routes a root TUN run left behind; safe while nothing runs. */
    fun restore(context: Context): Boolean = RootTunHelper.cleanup(context)
}
