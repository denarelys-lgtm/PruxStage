package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/** Respaldo externo al proceso: el PendingIntent sobrevive a una muerte normal del proceso. */
public final class PruxRecoveryScheduler {
    private static final String TAG = "PruxRecoveryScheduler";
    private static final int REQUEST_CODE = 9407;
    private static final long INTERVAL_MS = 10L * 60L * 1000L;
    private PruxRecoveryScheduler() {}

    public static void schedule(Context context) {
        Context app = context.getApplicationContext();
        try {
            Intent intent = new Intent(app, PruxRecoveryReceiver.class);
            intent.setAction("com.example.detectcamera.RECOVERY_TICK");
            PendingIntent pi = PendingIntent.getBroadcast(app, REQUEST_CODE, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long trigger = SystemClock.elapsedRealtime() + INTERVAL_MS;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo programar el pulso de recuperación", t);
        }
    }

    public static void cancel(Context context) {
        try {
            Intent intent = new Intent(context, PruxRecoveryReceiver.class);
            intent.setAction("com.example.detectcamera.RECOVERY_TICK");
            PendingIntent pi = PendingIntent.getBroadcast(context, REQUEST_CODE, intent,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (pi != null) {
                AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
                if (am != null) am.cancel(pi);
                pi.cancel();
            }
        } catch (Throwable ignored) {}
    }
}
