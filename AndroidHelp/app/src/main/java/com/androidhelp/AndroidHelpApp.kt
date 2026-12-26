package com.androidhelp

import android.app.Application
import com.androidhelp.di.AppGraph
import com.androidhelp.service.NotificationHelper

class AndroidHelpApp : Application() {

    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        NotificationHelper.ensureChannels(this)
    }
}