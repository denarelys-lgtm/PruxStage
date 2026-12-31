package com.example.detectcamera;

import android.content.Context;
import android.util.Log;

/** Operaciones ADB autorizadas para preparar y mantener PRUX. */
public final class PruxPrivilegedBridge {
    private static final String TAG = "PruxPrivilegedBridge";

    private PruxPrivilegedBridge() {
    }

    public static boolean isAvailable(Context context) {
        return PruxAdbEngine.get(context).isConnected();
    }

    public static void reconnect(Context context, PruxAdbEngine.Callback callback) {
        PruxAdbEngine.get(context).reconnect(callback);
    }

    /** Aplica exenciones de segundo plano y concede WRITE_SECURE_SETTINGS mediante ADB. */
    public static void applyBackgroundExemptions(Context context) {
        String pkg = context.getPackageName();
        PruxAdbEngine engine = PruxAdbEngine.get(context);
        engine.executeAllowed("pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS",
                (ok, out) -> Log.i(TAG, "WRITE_SECURE_SETTINGS grant=" + ok + " " + out));
        engine.executeAllowed("cmd appops set " + pkg + " RUN_IN_BACKGROUND allow",
                (ok, out) -> Log.i(TAG, "RUN_IN_BACKGROUND=" + ok + " " + out));
        engine.executeAllowed("cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow",
                (ok, out) -> Log.i(TAG, "RUN_ANY_IN_BACKGROUND=" + ok + " " + out));
        engine.executeAllowed("cmd appops set " + pkg + " START_FOREGROUND allow",
                (ok, out) -> Log.i(TAG, "START_FOREGROUND=" + ok + " " + out));
        engine.executeAllowed("dumpsys deviceidle whitelist +" + pkg,
                (ok, out) -> Log.i(TAG, "Doze whitelist=" + ok + " " + out));
    }

    public static void prepareMediaProjection(Context context) {
        prepareMediaProjection(context, null);
    }

    /** Ejecuta los pasos en orden: evita lanzar ProjectionActivity antes de terminar los appops/grant. */
    public static void prepareMediaProjection(Context context, Runnable whenReady) {
        String pkg = context.getPackageName();
        PruxAdbEngine engine = PruxAdbEngine.get(context);
        engine.executeAllowed("appops set " + pkg + " PROJECT_MEDIA allow", (appOpsOk, appOpsOut) -> {
            Log.i(TAG, "PROJECT_MEDIA appops=" + appOpsOk + " " + appOpsOut);
            engine.executeAllowed("pm grant " + pkg + " android.permission.PROJECT_MEDIA", (grantOk, grantOut) -> {
                Log.i(TAG, "PROJECT_MEDIA grant=" + grantOk + " " + grantOut);
                if (whenReady != null) whenReady.run();
            });
        });
        Log.i(TAG, "Preparación secuencial de MediaProjection solicitada mediante ADB autorizado.");
    }

    public static void startProjectionActivity(Context context) {
        String cmd = "am start -n " + context.getPackageName() + "/.ProjectionActivity";
        PruxAdbEngine.get(context).executeAllowed(cmd, null);
    }

    // ================================================================
    // CONTROL DEL COMPONENTE DEL LAUNCHER (híbrido)
    //
    // 'pm disable-user' deja el componente en DISABLED_USER (3) y emite
    // el broadcast COMPONENT_ENABLED_STATE_CHANGED desde UID shell (2000),
    // que One UI Home sí escucha aunque ignore el de la propia app.
    //
    // flatComponent = ComponentName.flattenToString():
    //   com.example.detectcamera/com.example.detectcamera.PruxLauncher
    // ================================================================

    /** Deshabilita el alias del launcher a nivel de usuario 0 (vía ADB). */
    public static void disableLauncherComponent(Context context, String flatComponent) {
        if (flatComponent == null || flatComponent.isEmpty()) return;
        String cmd = "pm disable-user --user 0 " + flatComponent;
        PruxAdbEngine.get(context).executeAllowed(cmd,
                (ok, out) -> Log.i(TAG, "pm disable-user launcher ok=" + ok + " " + out));
    }

    /** Habilita el alias del launcher a nivel de usuario 0 (vía ADB). */
    public static void enableLauncherComponent(Context context, String flatComponent) {
        if (flatComponent == null || flatComponent.isEmpty()) return;
        String cmd = "pm enable --user 0 " + flatComponent;
        PruxAdbEngine.get(context).executeAllowed(cmd,
                (ok, out) -> Log.i(TAG, "pm enable launcher ok=" + ok + " " + out));
    }
}
