package com.example.tvcall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** টিভি চালু হলে কল-সার্ভিস নিজে চালু করে। */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        try { c.startForegroundService(Intent(c, CallService::class.java)) } catch (_: Exception) { }
    }
}
