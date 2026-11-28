package com.follow.clash.service

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import com.follow.clash.common.GlobalState
import com.follow.clash.service.modules.ServiceModules
import com.follow.clash.service.takeover.PackageNames
import com.follow.clash.service.takeover.RootTunHelper
import com.follow.clash.service.takeover.RootTunTakeover
import com.follow.clash.service.takeover.TakeoverRunner
import kotlinx.coroutines.launch

class RootTunService : Service(), ManagedService {
    private val modules = ServiceModules(this)
    private val binder = LocalBinder()
    private val runner by lazy {
        TakeoverRunner(RootTunTakeover(this), PackageNames(packageManager))
    }

    override fun onDestroy() {
        try {
            cleanup()
        } finally {
            super.onDestroy()
        }
    }

    override fun onLowMemory() {
        lowCoreMemory()
        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        trimCoreMemory(level)
        super.onTrimMemory(level)
    }

    inner class LocalBinder : Binder() {
        val service: RootTunService
            get() = this@RootTunService
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun start() {
        try {
            modules.start()
            runner.start(requireNotNull(ServiceConfig.vpnOptions) { "VPN options are missing" }) {
                handleTakeoverLost()
            }
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    override fun stop() {
        try {
            cleanup()
        } finally {
            stopSelf()
        }
    }

    private fun cleanup() {
        try {
            modules.stop()
        } finally {
            runner.stop()
        }
    }

    // A helper that died took nothing down with it, so its rules are removed before the
    // app layer settles the run as stopped.
    private fun handleTakeoverLost() {
        GlobalState.launch {
            runner.stop()
            RootTunHelper.cleanup(this@RootTunService)
            notifyRootTunLost()
        }
    }
}
