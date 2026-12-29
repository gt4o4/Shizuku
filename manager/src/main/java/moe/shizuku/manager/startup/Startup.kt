package moe.shizuku.manager.startup

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbPort
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.starter.Starter
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * The server back by itself after a start of the phone, on Android 11 and 12.
 *
 * Those write down which networks wireless debugging is trusted on and cannot read it back at the next start
 * (r.android.com/2128832). Nothing on the phone could open it from then on, and the user needed a computer. What
 * does last is that it was on, and adbd opens its port by that alone. Android closes it twice: when Wi-Fi goes
 * away at the end of a shutdown, and at the end of a start, when it looks at the network. So we switch it on when
 * the phone goes down and keep it on over both, see [Hold]. Then adbd is ours to ask, before the first unlock and
 * without a network.
 *
 * At a start the time is short. Android wants [StartupService], the service of the app that owns the user, before
 * it can have it, puts the process off until the start is over, and looks at the network 0.6 seconds after that.
 * Setting up the app took all but four hundredths of them. So holding is the first thing that the process does,
 * see [begin], and the app comes after it. Nothing of an app runs earlier: a job that Android had stored came
 * later still.
 *
 * What happened, down and up, is in files/startup.log of the storage that is open before the unlock.
 */
@RequiresApi(Build.VERSION_CODES.N)
internal object Startup {
    private const val TAG = "Startup"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val NETWORKS = "networks"
    private const val LOG_SIZE = 200_000L

    /** A phone that has been up for longer is not starting. */
    private const val START = 180_000L

    /** Android looks at the network within a second of the end of a start. Nothing of ours is in the way of holding then. */
    private const val LOOKING = 3_000L

    /** By then it has, whatever kept it. */
    private const val LOOKED = 15_000L

    /** By then adbd is up, if it comes. */
    private const val PATIENCE = 30_000L

    /** By then a phone that goes down is down. It took one forty seconds. */
    private const val DOWN = 180_000L

    /** By then Android has found the port that it has had opened. It looks once a second. */
    private const val SETTLED = 2_000L

    /** Android 13 reads its networks back. Before 11 there is no wireless debugging. */
    val isNeeded = Build.VERSION.SDK_INT in Build.VERSION_CODES.R..Build.VERSION_CODES.S_V2

    private lateinit var context: Context
    private val resolver get() = context.contentResolver
    private val kept: SharedPreferences by lazy { context.getSharedPreferences("startup", Context.MODE_PRIVATE) }

    /** Where wireless debugging is trusted, by the addresses of the access points. */
    private val networks: Set<String> get() = kept.getStringSet(NETWORKS, emptySet())!!

    private fun file(name: String) = File(context.filesDir, "startup.$name")

    /** This start of the phone, by the name that the kernel gave it. */
    private val boot: String by lazy { File("/proc/sys/kernel/random/boot_id").readText().trim() }

    /** Was there already, for this start of the phone. */
    private val isDone get() = file("done").run { exists() && readText() == boot }

    /** The last start ended in the middle of this. The phone is not brought there again. */
    private val broke get() = file("under-way").run { exists() && readText() != boot }

    @Volatile
    private var hold: Hold? = null
    @Volatile
    private var goesDown = false
    private var trial = false
    private var held = 0L

    /** The phone goes down. What is on now stays on, to the end and over it. */
    @Synchronized
    fun goDown(trial: Boolean = false) {
        if (hold?.isOver == false) return
        goesDown = true
        try {
            rememberNetworks()
            note("the phone goes down${if (trial) " (trial)" else ""}; wireless debugging is $onOrOff")
            if (Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, 0) == 0) return note("USB debugging is off, adbd will not be there")
            wireless = true
            // Off again at once where Android does not know the network, or has none.
            Thread.sleep(700)
            if (!wireless) return note("Android does not leave it on here")
            hold = Hold(DOWN)
            note("holding it")
            if (trial) {
                Thread.sleep(4000)
                file("trial").createNewFile()
                hold?.close()
                note("let go of it, ${hold?.said}; it is $onOrOff")
                // Android wants the service back, and has it in a new process.
                Process.killProcess(Process.myPid())
            }
        } catch (e: Exception) {
            note(Log.getStackTraceString(e))
        }
    }

    /** The first thing that the process does. It is one that Android has just let go where the phone comes up. */
    fun begin(base: Context) {
        context = base.createDeviceProtectedStorageContext()
        if (!isNeeded || Process.myUid() / 100_000 != 0) return
        try {
            trial = file("trial").delete()
            if (!trial && (SystemClock.elapsedRealtime() > START || isDone || broke) || !wireless) return
            hold = Hold(DOWN)
            held = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            note(Log.getStackTraceString(e))
        }
    }

    /** The app is set up. */
    fun goOn() {
        if (!isNeeded || Process.myUid() / 100_000 != 0) return
        val hold = hold
        if (hold == null) {
            if (SystemClock.elapsedRealtime() > START || isDone) return
            note("the phone comes up; " + if (broke) "the last start ended in the middle of this, so not now" else "wireless debugging did not last, and nothing here can open it")
            file("under-way").delete()
            file("done").writeText(boot)
            return
        }
        thread(name = "startup") {
            note("the phone comes up${if (trial) " (trial)" else ""}; the user is ${if (unlocked) "unlocked" else "locked"}")
            note("holding wireless debugging since %.2f, in a process since %.2f".format(held / 1000.0, began / 1000.0))
            try {
                // On the disk before anything can happen.
                FileOutputStream(file("under-way")).use { it.write(boot.toByteArray()); it.fd.sync() }
                startServer(hold)
            } catch (e: Throwable) {
                note(Log.getStackTraceString(e))
            } finally {
                hold.close()
                note("let go of it, ${hold.said}")
                file("done").writeText(boot)
                file("under-way").delete()
            }
            switchOff()
        }
    }

    private fun startServer(hold: Hold) {
        while (!booted) Thread.sleep(20)
        hold.endIn(LOOKED)
        note("the start is over")
        Thread.sleep(LOOKING)
        val until = SystemClock.elapsedRealtime() + PATIENCE
        var port = AdbPort.find()
        while (port == null && SystemClock.elapsedRealtime() < until) port = AdbPort.find()
        if (port == null) return note("nothing answers as adbd")
        note("adbd answers")
        val key = key()
        var tries = 0
        while (true) try {
            return startServer(port ?: AdbPort.find() ?: error("adbd does not answer any more"), key)
        } catch (e: Exception) {
            note("$e")
            if (++tries == 5) throw e
            port = null
            Thread.sleep(300)
        }
    }

    private fun startServer(port: Int, key: AdbKey) = AdbClient("127.0.0.1", port, key).use { adb ->
        adb.connect()
        note("connected")
        val networks = networks
        val said = StringBuilder()
        adb.command("shell:" + telling(networks) + Starter.internalCommand) { said.append(String(it)) }
        note("told Android ${networks.size} networks")
        said.trim().lines().forEach(::note)
        check("exit with 0" in said) { "no server" }
    }

    /** The keystore has it before the first unlock too. Where it does not, there is time: the port stays open now. */
    private fun key(): AdbKey {
        var said = false
        while (true) try {
            return AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku").also { note("have the key") }
        } catch (e: Exception) {
            if (unlocked) throw e
            if (!said) note("no key before the unlock: $e")
            said = true
            Thread.sleep(1000)
        }
    }

    /**
     * Android itself would have switched it off by now. But told of a network that it is in it switches it on, as
     * soon as it gets to that, and says "on" once more when it has found the port. So we look for half a minute, and
     * not more often than this: with an answer to each "on" at once, by an observer of the setting, Android found
     * the port of the time before and said "on" again, 48 times in 1.2 seconds.
     *
     * Where it is off, Android is told the networks that it has missed.
     */
    private fun switchOff() {
        wireless = false
        var hasAll = false
        repeat(15) {
            Thread.sleep(SETTLED)
            if (goesDown) return
            if (wireless) {
                wireless = false
                note("switched off again")
            } else if (!hasAll) {
                hasAll = tellMissed()
            }
        }
    }

    /**
     * Android takes no network while wireless debugging is on, and the one that it is in switches it on. So of those
     * that it is told in a row it misses all that come after that one. Says whether it has them all.
     */
    private fun tellMissed(): Boolean {
        try {
            val known = knownNetworks()
            // Of a row it has the first at least. So there is no server yet that could say.
            if (known.isEmpty()) return false
            val missed = networks - known
            if (missed.isEmpty()) {
                note("Android has all ${networks.size} networks")
                return true
            }
            shell("sh", "-c", telling(missed))
            note("told Android ${missed.size} networks that it had missed")
        } catch (e: Exception) {
            note("$e")
        }
        return false
    }

    /**
     * Those that Android has are ours too. What it has not stays in ours all the same: it loses them at a start, and
     * can miss some of those that it is told afterwards.
     */
    fun rememberNetworks() {
        try {
            val known = knownNetworks()
            if (!networks.containsAll(known)) kept.edit().putStringSet(NETWORKS, networks + known).commit()
        } catch (e: Exception) {
            Log.w(TAG, "networks", e)
        }
    }

    /** From what Android itself has written down, which its report on adb has in it. */
    private fun knownNetworks(): Set<String> =
        // Binary XML: a text has its length before it, 17 for the address of an access point.
        Regex("\u0000\u0011((?:[0-9a-f]{2}:){5}[0-9a-f]{2})").findAll(shell("dumpsys", "adb")).map { it.groupValues[1] }.toSet()

    /** What the shell user is told by a command. Nothing where no server runs to have it from. */
    private fun shell(vararg command: String): String {
        val service = IShizukuService.Stub.asInterface(Shizuku.getBinder() ?: return "")
        return ParcelFileDescriptor.AutoCloseInputStream(service.newProcess(command, null, null).inputStream)
            .use { String(it.readBytes(), Charsets.ISO_8859_1) }
    }

    /** IAdbManager.allowWirelessDebugging(always, address) for each, by the number that it has in this Android. */
    private fun telling(networks: Set<String>) = networks.joinToString("") { "service call adb $allow i32 1 s16 $it > /dev/null; " }

    @delegate:SuppressLint("PrivateApi", "BlockedPrivateApi")
    private val allow by lazy {
        Class.forName("android.debug.IAdbManager\$Stub").getDeclaredField("TRANSACTION_allowWirelessDebugging")
            .apply { isAccessible = true }.getInt(null)
    }

    private val booted: Boolean
        @SuppressLint("PrivateApi")
        get() = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "sys.boot_completed") == "1"

    private val unlocked get() = context.getSystemService(UserManager::class.java).isUserUnlocked

    private var wireless: Boolean
        get() = Settings.Global.getInt(resolver, ADB_WIFI_ENABLED, 0) == 1
        set(on) {
            Settings.Global.putInt(resolver, ADB_WIFI_ENABLED, if (on) 1 else 0)
        }

    private val onOrOff get() = if (wireless) "on" else "off"

    /** When the process was made, in milliseconds since the phone came up. The kernel counts hundredths. */
    private val began get() = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')[19].toLong() * 10

    /** Not behind the lock of [goDown], which a line of [Hold] would wait for. */
    private val oneLine = Any()

    private fun note(line: String) = synchronized(oneLine) {
        Log.i(TAG, line)
        runCatching {
            val log = file("log")
            if (log.length() > LOG_SIZE) log.renameTo(file("1.log"))
            log.appendText("%1\$tF %1\$tT %2$.2f %3\$s\n".format(System.currentTimeMillis(), SystemClock.elapsedRealtime() / 1000.0, line))
        }
        Unit
    }

    /**
     * Keeps wireless debugging on while Android wants it off.
     *
     * Android only writes the setting, and an observer of its own closes the port by what the setting is when it
     * gets to read it. Whoever writes "on" again before that has it stay open. To answer when Android tells of the
     * change is too late: that observer is in the process that keeps the settings, and we heard of it after four
     * milliseconds, with the port gone 25 times out of 25. So write all the time. One write at a time from an app
     * lost the race once in a hundred times, waiting for its turn between two processes. So the provider gets lists,
     * which it writes without a stop, and two threads, each for the moment between two lists of the other: that
     * lost 3 times out of 2789.
     */
    private class Hold(limit: Long) : Closeable {
        @Volatile
        private var until = SystemClock.elapsedRealtime() + limit

        val isOver get() = SystemClock.elapsedRealtime() >= until

        fun endIn(millis: Long) {
            until = SystemClock.elapsedRealtime() + millis
        }

        private val wantedOff = AtomicInteger()

        val said get() = "Android wanted it off ${wantedOff.get()} times"

        init {
            // Ours from here on, so that a list changes something only where somebody else has written.
            wireless = true
        }

        private val threads = ContentValues().run {
            put(Settings.NameValueTable.NAME, ADB_WIFI_ENABLED)
            put(Settings.NameValueTable.VALUE, "1")
            val list = Array(500) { this }
            List(2) {
                thread(name = "hold-$it") {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    try {
                        while (!isOver) if (resolver.bulkInsert(Settings.Global.CONTENT_URI, list) > 0) tell()
                    } catch (e: RuntimeException) {
                        // The system went first.
                    }
                }
            }
        }

        /** On a thread of its own, as this one has something else to do. The first few say all there is to say. */
        private fun tell() {
            val times = wantedOff.incrementAndGet()
            if (times <= 5) thread { note("Android wants it off") }
        }

        override fun close() {
            until = 0
            threads.forEach { it.join() }
        }
    }
}
