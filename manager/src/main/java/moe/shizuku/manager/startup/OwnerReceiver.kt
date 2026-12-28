package moe.shizuku.manager.startup

import android.app.admin.DeviceAdminReceiver

/** What makes the app one that may own the user, which is what [StartupService] is started for. */
class OwnerReceiver : DeviceAdminReceiver()
