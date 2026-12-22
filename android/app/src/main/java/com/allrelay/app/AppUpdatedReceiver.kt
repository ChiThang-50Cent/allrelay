package com.allrelay.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** An update stops the app, so restart the service that lets the PC manage wireless ADB. */
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            AllRelayService.ensureRunning(context)
        }
    }
}
