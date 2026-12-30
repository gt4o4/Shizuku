package moe.shizuku.manager.startup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.utils.ShizukuStateMachine.State

/**
 * After a start of the phone the terminal runs what is in its ~/.termux/boot, as Termux does with Termux:Boot.
 *
 * It is the other package of our user, whose service for commands is open to the shell user and to nobody else but
 * its own user, which is us. Android tells of the start once the phone is unlocked: the terminal's files are closed
 * before. We wait for our server then, since such a program may want rish, and do without it where none comes.
 */
class TerminalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean()
        lateinit var whenUp: (State) -> Unit
        val go = Runnable {
            if (!done.compareAndSet(false, true)) return@Runnable
            ShizukuStateMachine.removeListener(whenUp)
            boot(app)
        }
        whenUp = { if (it == State.RUNNING) handler.post(go) }
        ShizukuStateMachine.addListener(whenUp)
        val comes = ShizukuSettings.getStartOnBoot(app) || ShizukuSettings.getWatchdog()
        handler.postDelayed(go, if (comes) PATIENCE else 0)
    }

    private fun boot(context: Context) {
        val user = context.packageManager.getPackagesForUid(Process.myUid()).orEmpty()
        for (terminal in user) {
            if (terminal == context.packageName) continue
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent("$terminal.EXEC").setClassName(terminal, SERVICE).putExtra("$terminal.EXEC_CMD", COMMAND)
                )
                Log.i(TAG, "$terminal runs its boot programs, server: ${ShizukuStateMachine.get()}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "$terminal does not run its boot programs", e)
            }
        }
    }

    private companion object {
        const val TAG = "Terminal"
        const val SERVICE = "com.termux.app.ShellControlService"

        /** By then a server is up that comes at all. */
        const val PATIENCE = 120_000L

        /**
         * All at once, and none waits for another. The terminal's service stays until the last of them ends, or
         * Android could end the terminal with those that still run. What they say is in one file, that of the
         * last start.
         */
        const val COMMAND = "exec > \"\$HOME\"/.termux/boot.log 2>&1 < /dev/null; date; " +
            "for program in \"\$HOME\"/.termux/boot/*; do " +
            "[ ! -x \"\$program\" ] || { echo \"\$program\"; \"\$program\"; } & done; wait"
    }
}
