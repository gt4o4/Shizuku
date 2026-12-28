package moe.shizuku.manager.startup

import android.app.admin.DeviceAdminService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.concurrent.thread
import rikka.shizuku.Shizuku

/**
 * What Android keeps running for the app that owns the user, from the end of a start of the phone on. That has the
 * process there when it comes up, and somebody to be told when it goes down. The work is [Startup]'s.
 */
@RequiresApi(Build.VERSION_CODES.O)
class StartupService : DeviceAdminService() {

    private val goesDown = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = Startup.goDown()
    }

    private val serverIsThere = Shizuku.OnBinderReceivedListener { thread { Startup.rememberNetworks() } }

    override fun onCreate() {
        super.onCreate()
        if (!Startup.isNeeded) return
        registerReceiver(goesDown, IntentFilter(Intent.ACTION_SHUTDOWN))
        Shizuku.addBinderReceivedListenerSticky(serverIsThere)
    }

    override fun onDestroy() {
        if (Startup.isNeeded) {
            unregisterReceiver(goesDown)
            Shizuku.removeBinderReceivedListener(serverIsThere)
        }
        super.onDestroy()
    }

    /** By a word of the app itself: down and up again, in a new process, all but the start of the phone in between. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == TRY) thread(name = "trial") { Startup.goDown(trial = true) }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        private const val TRY = "moe.shizuku.manager.startup.TRY"
    }
}
