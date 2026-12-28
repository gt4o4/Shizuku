package rikka.shizuku.shell;

import android.app.ActivityManagerNative;
import android.app.IActivityManager;
import android.content.Intent;
import android.content.pm.PermissionInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.system.Os;
import android.text.TextUtils;

import java.io.File;
import java.util.Objects;

import dalvik.system.BaseDexClassLoader;

public class ShizukuShellLoader {

    private static String[] args;
    private static String callingPackage;
    private static Handler handler;

    private static final Binder receiverBinder = new Binder() {

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == 1) {
                IBinder binder = data.readStrongBinder();

                String sourceDir = data.readString();
                if (binder != null) {
                    handler.post(() -> onBinderReceived(binder, sourceDir));
                } else {
                    System.err.println("Server is not running");
                    System.err.flush();
                    System.exit(1);
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private static void requestForBinder() throws Exception {
        Bundle data = new Bundle();
        data.putBinder("binder", receiverBinder);

        String managerApplicationId = System.getenv("MANAGER_APPLICATION_ID");
        if (TextUtils.isEmpty(managerApplicationId) || "MANAGER_PKG".equals(managerApplicationId)) {
            managerApplicationId = installedAs();
        }
        if (managerApplicationId == null) {
            managerApplicationId = builtFor();
        }

        Intent intent = new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                .setPackage(managerApplicationId)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra("data", data);

        IBinder amBinder = ServiceManager.getService("activity");
        IActivityManager am;
        if (Build.VERSION.SDK_INT >= 26) {
            am = IActivityManager.Stub.asInterface(amBinder);
        } else {
            am = ActivityManagerNative.asInterface(amBinder);
        }

        // broadcastIntent will fail on Android 8.x
        //  com.android.server.am.ActivityManagerService.isInstantApp(ActivityManagerService.java:18547)
        //  com.android.server.am.ActivityManagerService.broadcastIntentLocked(ActivityManagerService.java:18972)
        //  com.android.server.am.ActivityManagerService.broadcastIntent(ActivityManagerService.java:19703)
        //
        try {
            am.broadcastIntent(null, intent, null, null, 0, null, null,
                    null, -1, null, true, false, 0);
        } catch (Throwable e) {
            if ((Build.VERSION.SDK_INT != Build.VERSION_CODES.O && Build.VERSION.SDK_INT != Build.VERSION_CODES.O_MR1)
                    || !Objects.equals(e.getMessage(), "Calling application did not provide package name")) {
                throw e;
            }

            System.err.println("broadcastIntent fails on Android 8.0 or 8.1, fallback to startActivity");
            System.err.flush();

            Intent activityIntent = Intent.createChooser(
                    new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                            .putExtra("data", data),
                    "Request binder from Shizuku"
            );

            am.startActivityAsUser(null, callingPackage, activityIntent, null, null, null, 0, 0, null, null, Os.getuid() / 100000);
        }
    }

    /**
     * The manager as it is installed here: the package that defines Shizuku's permission.
     * It can be installed under a name of the user's choosing (Settings, Stealth mode), and
     * this is what the manager itself tells a client to ask for in place of a package name
     * (StealthTutorialActivity, getShizukuPackageName).  Without it a rish that was not
     * exported again after the rename asks a package that is gone, and waits for nothing.
     *
     * By name, as below: the permission service is Android 11's, and before that the
     * package service has the same call.  Null where neither answers or nothing defines it.
     */
    private static String installedAs() {
        String[][] services = {
                {"permissionmgr", "android.permission.IPermissionManager$Stub"},
                {"package", "android.content.pm.IPackageManager$Stub"},
        };
        for (String[] service : services) {
            try {
                Object manager = Class.forName(service[1])
                        .getMethod("asInterface", IBinder.class)
                        .invoke(null, ServiceManager.getService(service[0]));
                PermissionInfo info = (PermissionInfo) manager.getClass()
                        .getMethod("getPermissionInfo", String.class, String.class, int.class)
                        .invoke(manager, "moe.shizuku.manager.permission.API_V23", callingPackage, 0);
                if (info != null && !TextUtils.isEmpty(info.packageName)) {
                    return info.packageName;
                }
            } catch (ReflectiveOperationException | RuntimeException notThisOne) {
                // the next one, or the name this dex was built for
            }
        }
        return null;
    }

    /**
     * The manager this dex was built for.  Gradle writes it into BuildConfig; a build with
     * plain javac + d8 has no such class and means upstream's manager.  By name, so that this
     * file compiles without it.
     */
    private static String builtFor() {
        try {
            return (String) Class.forName("rikka.shizuku.shell.BuildConfig")
                    .getField("MANAGER_APPLICATION_ID").get(null);
        } catch (ReflectiveOperationException | RuntimeException noBuildConfig) {
            return "moe.shizuku.privileged.api";
        }
    }

    /**
     * Hands off to a shell client: our own rish client where it is compiled into the SAME
     * dex as this loader (common/pkgs/rish.nix in the nix-on-droid config does that), and
     * the manager's shell otherwise, as upstream does.
     *
     * Our client is reached by name through the system classloader.  Reflection rather
     * than a direct call keeps this file free of any compile-time dependency on it, so it
     * still compiles standalone, and the manager's own build, which has no such class,
     * falls through to its shell.
     *
     * The client never returns: it calls System.exit with the remote command's real
     * status.  Were it ever to return, control would fall back to Looper.loop() --
     * which never returns either, since prepareMainLooper() forbids quit -- and the
     * command would hang.  That is deliberately a deterministic hang rather than a
     * timing-dependent wrong exit code.
     */
    private static void onBinderReceived(IBinder binder, String sourceDir) {
        try {
            Class<?> cls;
            try {
                cls = Class.forName("rikka.rish.nix.Client");
            } catch (ClassNotFoundException notOurDex) {
                System.out.println("Entering shell...");
                cls = managerShell(sourceDir);
            }
            cls.getDeclaredMethod("main", String[].class, String.class,
                            IBinder.class, Handler.class)
                    .invoke(null, args, callingPackage, binder, handler);
        } catch (ClassNotFoundException tr) {
            System.err.println("Class not found");
            System.err.println("Make sure you have Shizuku v12.0.0 or above installed");
            System.err.flush();
            System.exit(1);
        } catch (Throwable tr) {
            tr.printStackTrace(System.err);
            System.err.flush();
            System.exit(1);
        }
    }

    /**
     * Upstream's way in: moe.shizuku.manager.shell.Shell out of the INSTALLED manager APK.
     *
     * Upstream reads the instruction set through stub.dalvik.system.VMRuntimeHidden, a
     * compile-only stub that only the dev.rikka.tools.refine Gradle plugin can resolve:
     * built with plain javac + d8 it left a dangling reference and died,
     *
     *   java.lang.NoClassDefFoundError: Failed resolution of:
     *     Lstub/dalvik/system/VMRuntimeHidden;
     *       at rikka.shizuku.shell.ShizukuShellLoader.onBinderReceived
     *
     * So dalvik.system.VMRuntime is asked by name here, which a program started by
     * app_process may do, and this file needs neither the stub nor the plugin.
     */
    private static Class<?> managerShell(String sourceDir) throws ReflectiveOperationException {
        var base = sourceDir.substring(0, sourceDir.lastIndexOf('/'));
        Class<?> vm = Class.forName("dalvik.system.VMRuntime");
        Object runtime = vm.getMethod("getRuntime").invoke(null);
        String librarySearchPath = base + "/lib/" + vm.getMethod("vmInstructionSet").invoke(runtime);
        String systemLibrarySearchPath = System.getProperty("java.library.path");
        if (!TextUtils.isEmpty(systemLibrarySearchPath)) {
            librarySearchPath += File.pathSeparatorChar + systemLibrarySearchPath;
        }
        var classLoader = new BaseDexClassLoader(sourceDir, null, librarySearchPath, ClassLoader.getSystemClassLoader());
        return classLoader.loadClass("moe.shizuku.manager.shell.Shell");
    }

    public static void main(String[] args) {
        ShizukuShellLoader.args = args;

        // RISH_APPLICATION_ID only.  Upstream first tries the package-manager
        // auto-detect for this uid and uses it when exactly one package matches.
        // Dropped here for two reasons:
        //
        //  * it is the ONLY use of dev.rikka.hidden:compat, and unlike the hidden-API
        //    stubs that jar must be DEXED -- keeping it would ship third-party code
        //    inside bin/rish, which otherwise holds only this loader and our client;
        //  * auto-detection silently outranks the environment.  Run from uid 2000 --
        //    e.g. a nested rish session -- it resolves com.android.shell, ignores
        //    RISH_APPLICATION_ID and attaches as the wrong package.
        //
        // The wrapper always exports RISH_APPLICATION_ID, and the server validates
        // the name against getPackagesForUid(callingUid) anyway, so a wrong value
        // fails loudly rather than silently.
        String packageName = System.getenv("RISH_APPLICATION_ID");
        if (TextUtils.isEmpty(packageName) || "PKG".equals(packageName)) {
            abort("RISH_APPLICATION_ID is not set, please set this environment variable in rish to the package name of the terminal app");
            System.exit(1);
        }

        ShizukuShellLoader.callingPackage = packageName;

        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        handler = new Handler(Looper.getMainLooper());

        try {
            requestForBinder();
        } catch (Throwable tr) {
            tr.printStackTrace(System.err);
            System.err.flush();
            System.exit(1);
        }

        handler.postDelayed(() -> abort(
                String.format(
                        "Request timeout. " +
                        "If you are using stealth mode, MANAGER_APPLICATION_ID may not be correct. Please set this environment variable in rish to the package name of Shizuku.\n" +
                        "Otherwise, the connection between the current app (%1$s) and Shizuku app may be blocked by your system. " +
                        "Please disable all battery optimization features for both current app (%1$s) and Shizuku app.",
                        packageName)
        ), 5000);

        Looper.loop();
        System.exit(0);
    }

    private static void abort(String message) {
        System.err.println(message);
        System.err.flush();
        System.exit(1);
    }
}
