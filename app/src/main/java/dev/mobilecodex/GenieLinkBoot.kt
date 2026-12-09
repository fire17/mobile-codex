package dev.mobilecodex

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Tami AC192E9B: the paired link comes back after a reboot or an app update, with no tap. */
class GenieLinkBoot : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> GenieLinkService.autoStart(ctx)
        }
    }
}
