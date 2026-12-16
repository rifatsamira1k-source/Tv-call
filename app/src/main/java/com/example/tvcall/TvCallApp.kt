package com.example.tvcall

import android.app.Application

class TvCallApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            Diag.saveCrash(e, t.name)
            old?.uncaughtException(t, e)
        }
    }
}
