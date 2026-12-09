package no.oktodrive.app

import android.app.Application

class OktoDriveApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticJournal.installCrashHandler(this)
    }
}
