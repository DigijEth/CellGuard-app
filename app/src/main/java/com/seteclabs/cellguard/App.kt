package com.seteclabs.cellguard

import android.app.Application
import com.topjohnwu.superuser.Shell

/**
 * Application entry point. Configures libsu's default shell BEFORE any
 * Shell.cmd() call so the main shell is created as root. Without this explicit
 * builder the default main shell can fail to acquire root on KernelSU (the
 * commands then run in the app's own untrusted_app domain and can't touch
 * /proc/cgcap or /data/adb). FLAG_MOUNT_MASTER runs su in the global mount
 * namespace so the module paths under /data/adb are visible.
 */
class App : Application() {
    companion object {
        init {
            Shell.enableVerboseLogging = true
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_MOUNT_MASTER or Shell.FLAG_REDIRECT_STDERR)
                    .setTimeout(20)
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Warm the root shell early so the first UI/service call is fast and
        // any grant prompt happens up front.
        Shell.getShell { /* main shell created (root if granted) */ }
    }
}
