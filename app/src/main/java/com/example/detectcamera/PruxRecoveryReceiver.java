package com.example.detectcamera;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.core.content.ContextCompat;

/** Punto de reentrada cuando el proceso de PRUX ya no existe. */
public final class PruxRecoveryReceiver extends BroadcastReceiver {
    private static final String TAG = "PruxRecoveryReceiver";

    @Override public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        // Siempre rearmar primero: si el arranque falla, habrá otra oportunidad.
        PruxRecoveryScheduler.schedule(app);
        boolean processRecovery = !ServerService.isAlive();
        if (processRecovery) {
            Log.w(TAG, "Proceso/servicio ausente; reconstruyendo PRUX tras evento de recuperación.");
            try {
                ContextCompat.startForegroundService(app, new Intent(app, ServerService.class));
            } catch (Throwable t) {
                Log.e(TAG, "No se pudo reconstruir ServerService", t);
            }
        }

        boolean cameraWanted = CameraService.isCameraRequested(app);
        boolean projectionWanted = CameraService.isScreenCaptureRequested(app);
        boolean cameraMissing = CameraService.getInstance() == null;
        if ((cameraWanted || projectionWanted) && cameraMissing) {
            try {
                Intent camera = new Intent(app, CameraService.class);
                camera.setAction("com.example.detectcamera.ACTION_RECOVER_CAMERA");
                ContextCompat.startForegroundService(app, camera);
            } catch (Throwable t) {
                Log.e(TAG, "No se pudo reconstruir CameraService", t);
            }
        }

        // Conserva el flujo Xiaomi original: reconectar ADB -> aplicar permisos -> abrir
        // ProjectionActivity. Nunca se fabrica ni se reutiliza un token de proyección viejo.
        if (projectionWanted && processRecovery) {
            PruxAdbEngine engine = PruxAdbEngine.get(app);
            engine.startPersistentMonitoring();
            engine.reconnect((ok, message) -> {
                if (!ok) {
                    Log.w(TAG, "ADB no disponible para recuperar proyección: " + message);
                    return;
                }
                try {
                    PruxPrivilegedBridge.applyBackgroundExemptions(app);
                    PruxPrivilegedBridge.prepareMediaProjection(app,
                            () -> PruxPrivilegedBridge.startProjectionActivity(app));
                } catch (Throwable t) {
                    Log.e(TAG, "Falló la preparación de MediaProjection", t);
                }
            });
        }
    }
}
