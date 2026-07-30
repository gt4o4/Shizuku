package rikka.shizuku.shell;

import android.app.ActivityManagerNative;
import android.app.IActivityManager;
import android.content.Intent;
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

import java.util.Objects;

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

    private static void requestForBinder() throws RemoteException {
        Bundle data = new Bundle();
        data.putBinder("binder", receiverBinder);

        Intent intent = new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                .setPackage("moe.shizuku.privileged.api")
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
     * Hands off to our own rish client, which is compiled into the SAME dex as this
     * loader by common/pkgs/rish-nix.nix in the nix-on-droid config.  It is reached
     * by name through the system classloader, so none of upstream's classloader
     * plumbing is needed.
     *
     * Deleting that plumbing is what keeps this fork small.  Upstream loads
     * moe.shizuku.manager.shell.Shell out of the INSTALLED manager APK via
     * BaseDexClassLoader, which needs sourceDir, a library search path, and
     * VMRuntime#vmInstructionSet reached through a compile-only stub that only the
     * dev.rikka.tools.refine Gradle plugin can resolve.  Building with plain
     * javac + d8 left a dangling reference and died:
     *
     *   java.lang.NoClassDefFoundError: Failed resolution of:
     *     Lstub/dalvik/system/VMRuntimeHidden;
     *       at rikka.shizuku.shell.ShizukuShellLoader.onBinderReceived
     *
     * So the refine dependency is removed rather than worked around.  sourceDir is
     * now unused.
     *
     * Reflection rather than a direct call keeps this file free of any compile-time
     * dependency on the client, so it still compiles standalone.
     *
     * The client never returns: it calls System.exit with the remote command's real
     * status.  Were it ever to return, control would fall back to Looper.loop() --
     * which never returns either, since prepareMainLooper() forbids quit -- and the
     * command would hang.  That is deliberately a deterministic hang rather than a
     * timing-dependent wrong exit code.
     */
    private static void onBinderReceived(IBinder binder, String sourceDir) {
        try {
            Class.forName("rikka.rish.nix.Client")
                    .getDeclaredMethod("main", String[].class, String.class,
                            IBinder.class, Handler.class)
                    .invoke(null, args, callingPackage, binder, handler);
        } catch (ClassNotFoundException tr) {
            System.err.println("rikka.rish.nix.Client is missing from this dex");
            System.err.flush();
            System.exit(1);
        } catch (Throwable tr) {
            tr.printStackTrace(System.err);
            System.err.flush();
            System.exit(1);
        }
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
            abort("RISH_APPLICATION_ID is not set, set this environment variable to the id of current application (package name)");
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
                        "Request timeout. The connection between the current app (%1$s) and Shizuku app may be blocked by your system. " +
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
