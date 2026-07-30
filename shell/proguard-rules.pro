-keep class rikka.shizuku.shell.ShizukuShellLoader {
    public static void main(java.lang.String[]);
}

-allowaccessmodification
-repackageclasses

# The loader asks for it by name: a build with plain javac + d8 has no BuildConfig.
-keep class rikka.shizuku.shell.BuildConfig {
    public static final java.lang.String MANAGER_APPLICATION_ID;
}
