package com.example.detectcamera;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.util.Range;
import android.hardware.camera2.CameraCharacteristics;
import android.view.Surface;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.example.detectcamera.core.PruxCore;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Enumeration;

public class CameraService extends Service {

    private static final String CHANNEL_ID = "CameraServiceChannel";
    private static final String PROJECTION_CHANNEL_ID = "ProjectionPromptChannel";
    private static final int NOTIFICATION_ID = 1;
    private static final int PROJECTION_NOTIF_ID = 99;
    private static final int PUERTO_WEB = 8080;
    private static final String PREFS_RUNTIME = "prux_runtime_state";
    private static final String PREF_CAMERA_REQUESTED = "camera_requested";
    private static final String PREF_SCREEN_REQUESTED = "screen_capture_requested";
    private static final String ACTION_RECOVER_CAMERA = "com.example.detectcamera.ACTION_RECOVER_CAMERA";
    private static final String ACTION_PROJECTION_CANCELLED = "com.example.detectcamera.ACTION_PROJECTION_CANCELLED";

    private static final int MAX_REINTENTOS_CAMARA = 5;
    private static final long DELAY_REINTENTO_BASE_MS = 1500;
    private static final long DELAY_REINTENTO_MAX_MS = 60_000;
    private static final long DELAY_MODO_LENTO_MS = 60_000;

    private static CameraService instance;

    private volatile boolean cameraAwaitingUserAction;
    private volatile boolean serviceDestroying;
    private volatile long lastCameraFrameNanos;

    private WebServer webServer;
    private ScreenCaptureController screenCaptureController;
    private MediaProjection activeMediaProjection;
    // Evita que varias rutas de recuperación lancen diálogos/sesiones duplicados.
    private boolean projectionLaunchPending = false;
    private boolean projectionStartInProgress = false;

    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReaderCamera;
    private volatile boolean camaraActiva = false;
    private volatile boolean camaraAbriendo = false;
    private volatile boolean detencionVoluntaria = false;
    private volatile boolean modoLentoCamara = false;
    private int reintentosCamara = 0;
    private int camaraGeneracion = 0;
    private String selectedCameraId = "0";

    public static synchronized boolean isInstanceNull() {
        return instance == null;
    }

    public static synchronized CameraService getInstance() {
        return instance;
    }

    public static boolean isCameraRequested(Context context) {
        return context != null && context.getSharedPreferences(PREFS_RUNTIME, MODE_PRIVATE)
                .getBoolean(PREF_CAMERA_REQUESTED, false);
    }

    public static boolean isScreenCaptureRequested(Context context) {
        return context != null && context.getSharedPreferences(PREFS_RUNTIME, MODE_PRIVATE)
                .getBoolean(PREF_SCREEN_REQUESTED, false);
    }

    public synchronized boolean isCameraActive() {
        return camaraActiva && cameraDevice != null && captureSession != null;
    }

    public boolean isCameraAwaitingUserAction() {
        return cameraAwaitingUserAction;
    }

    private void setRuntimeFlag(String key, boolean value) {
        getSharedPreferences(PREFS_RUNTIME, MODE_PRIVATE).edit().putBoolean(key, value).apply();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        reportCoreState("camera", "STARTING", "CAMERA_SERVICE_STARTING");
        createNotificationChannel();

        PruxBackgroundBypass.aplicarExencionesBackground(this);

        try {
            Intent serverIntent = new Intent(this, ServerService.class);
            ContextCompat.startForegroundService(this, serverIntent);
        } catch (Throwable t) {
            Log.w("CameraService", "No se pudo asegurar ServerService", t);
        }

        backgroundThread = new HandlerThread("CameraServiceBackgroundThread");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DetectCamera::ServiceWakeLock");
            wakeLock.acquire();
        }

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DetectCamera::WifiLock");
            wifiLock.acquire();
        }

        iniciarServidor("", "");
        reportCoreState("camera", "RUNNING", "CAMERA_SERVICE_STARTED");

        // Tras una muerte inesperada del proceso/servicio, restaurar solo lo que
        // el usuario había solicitado previamente. Android aún puede exigir UI visible.
        if (isCameraRequested(this) && backgroundHandler != null) {
            backgroundHandler.postDelayed(() -> {
                if (!camaraActiva && !camaraAbriendo && isCameraRequested(this)) {
                    iniciarCamara();
                }
            }, 1200L);
        }

        if (isScreenCaptureRequested(this)) {
            reportCoreState("capture", "WAITING_PERMISSION", "PROJECTION_REAUTH_REQUIRED");
            backgroundHandler.postDelayed(this::mostrarNotificacionSolicitudProyeccion, 800L);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean esProyeccion = intent != null && "ACTION_START_PROJECTION".equals(intent.getAction());
        String action = intent == null ? null : intent.getAction();
        boolean esCancelacionProyeccion = ACTION_PROJECTION_CANCELLED.equals(action);
        if (esProyeccion) reportCoreState("capture", "STARTING", "PROJECTION_START_REQUESTED");

        actualizarNotificacionYServicio(esProyeccion);

        if (esCancelacionProyeccion) {
            synchronized (this) {
                projectionLaunchPending = false;
                projectionStartInProgress = false;
            }
            reportCoreState("capture", "WAITING_PERMISSION", "PROJECTION_PERMISSION_CANCELLED");
            Log.i("CameraService", "El diálogo de MediaProjection fue cancelado; solicitud liberada.");
            return START_STICKY;
        }

        if (ACTION_RECOVER_CAMERA.equals(action)) {
            cameraAwaitingUserAction = false;
            if (backgroundHandler != null) backgroundHandler.post(this::iniciarCamara);
        }

        if (esProyeccion) {
            cancelarNotificacionSolicitudProyeccion();
            int resultCode = intent.getIntExtra("EXTRA_RESULT_CODE", Activity.RESULT_CANCELED);

            Intent data;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                data = intent.getParcelableExtra("EXTRA_DATA", Intent.class);
            } else {
                data = intent.getParcelableExtra("EXTRA_DATA");
            }

            iniciarProyeccionPantalla(resultCode, data);
        } else if (intent != null) {
            String user = intent.getStringExtra("USER_PARAM");
            String pass = intent.getStringExtra("PASS_PARAM");
            if (webServer != null && user != null && !user.trim().isEmpty()
                    && pass != null && !pass.trim().isEmpty()) {
                webServer.setCredenciales(user, pass);
            }
        }

        return START_STICKY;
    }

    private void actualizarNotificacionYServicio(boolean incluirMediaProjection) {
        String ip = obtenerIpReal();
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPendingIntent = PendingIntent.getActivity(
                this, 4102, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentIntent(openPendingIntent)
                .setContentTitle("Servidor Transmitiendo")
                .setContentText("IP: " + ip + ":" + PUERTO_WEB)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification);
            return;
        }

        int types = 0;

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }

        if (incluirMediaProjection) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        }

        if (Build.VERSION.SDK_INT >= 34) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        }

        try {
            if (types != 0) {
                startForeground(NOTIFICATION_ID, notification, types);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (SecurityException e) {
            Log.w("CameraService", "startForeground falló con types=" + types + ", reintentando", e);
            PruxBackgroundBypass.aplicarExencionesBackground(this);

            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIFICATION_ID, notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
            } catch (Exception ex) {
                startForeground(NOTIFICATION_ID, notification);
            }
        }
    }

    private synchronized void iniciarServidor(String user, String pass) {
        try {
            webServer = WebServerManager.getOrStart(this);
            WebServerManager.attachCameraService(this);
            if (user != null && !user.trim().isEmpty()
                    && pass != null && !pass.trim().isEmpty()) {
                webServer.setCredenciales(user, pass);
            }

            String ip = obtenerIpReal();
       //     mostrarToastEnUI("Servidor Activo: http://" + ip + ":" + PUERTO_WEB);

            Intent intentIp = new Intent("com.example.detectcamera.UPDATE_IP");
            intentIp.setPackage(getPackageName());
            intentIp.putExtra("IP_ADDRESS", ip + ":" + PUERTO_WEB);
            sendBroadcast(intentIp);
        } catch (IOException e) {
            Log.e("CameraService", "Error WebServer: " + e.getMessage(), e);
        }
    }

    public void activarCapturaPantalla() {
        Handler handler = backgroundHandler;
        if (handler == null || serviceDestroying) {
            Log.w("CameraService", "No se puede solicitar MediaProjection: servicio no preparado.");
            return;
        }

        handler.post(() -> {
            synchronized (CameraService.this) {
                if (serviceDestroying) return;
                if (activeMediaProjection != null && screenCaptureController != null
                        && screenCaptureController.isRunning()) {
                    Log.d("CameraService", "MediaProjection ya está activa; solicitud duplicada ignorada.");
                    return;
                }
                if (projectionLaunchPending || projectionStartInProgress) {
                    Log.d("CameraService", "Solicitud de MediaProjection ya está en curso; duplicado ignorado.");
                    return;
                }
                projectionLaunchPending = true;
            }

            if (MediaProjectionHelper.isPruxAdbAvailable(this)) {
                // Preparar appops/grant en secuencia y lanzar la Activity solo
                // cuando la cola ADB haya terminado ambos comandos.
                PruxPrivilegedBridge.prepareMediaProjection(this, () -> {
                    synchronized (CameraService.this) {
                        if (!projectionLaunchPending || serviceDestroying) return;
                    }
                    PruxAdbEngine.get(this).executeAllowed(
                            "am start -n " + getPackageName() + "/.ProjectionActivity",
                            (ok, output) -> {
                                if (!ok) {
                                    Log.e("CameraService", "No se pudo lanzar ProjectionActivity por ADB: " + output);
                                    runOnBackground(() -> {
                                        synchronized (CameraService.this) {
                                            projectionLaunchPending = false;
                                        }
                                        mostrarNotificacionSolicitudProyeccion();
                                    });
                                } else {
                                    Log.i("CameraService", "ProjectionActivity lanzada por ADB.");
                                }
                            });
                });
            } else {
                synchronized (CameraService.this) {
                    projectionLaunchPending = false;
                }
                mostrarNotificacionSolicitudProyeccion();
            }
        });
    }

    private void runOnBackground(Runnable action) {
        Handler handler = backgroundHandler;
        if (handler != null) handler.post(action);
        else action.run();
    }

    private void mostrarNotificacionSolicitudProyeccion() {
        Intent pIntent = new Intent(this, ProjectionActivity.class);
        pIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, pIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, PROJECTION_CHANNEL_ID)
                .setContentTitle("Solicitud de Transmisión de Pantalla")
                .setContentText("Toca aquí para autorizar la captura de pantalla.")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pendingIntent, true)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build();

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(PROJECTION_NOTIF_ID, notification);
        }
    }

    private void cancelarNotificacionSolicitudProyeccion() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(PROJECTION_NOTIF_ID);
        }
    }

    private synchronized void iniciarProyeccionPantalla(int resultCode, Intent data) {
        projectionLaunchPending = false;

        if (resultCode != Activity.RESULT_OK || data == null) {
            projectionStartInProgress = false;
            reportCoreState("capture", "WAITING_PERMISSION", "SCREEN_CAPTURE_PERMISSION_NOT_GRANTED");
            Log.w("CameraService", "El usuario no autorizó MediaProjection; no se inicia una sesión.");
            return;
        }

        // No detener y recrear una sesión válida: Android trata los tokens de
        // MediaProjection como recursos de un solo uso y un callback tardío de
        // la sesión anterior podía borrar el estado de la nueva.
        if (activeMediaProjection != null && screenCaptureController != null
                && screenCaptureController.isRunning()) {
            projectionStartInProgress = false;
            Log.w("CameraService", "Resultado duplicado ignorado: MediaProjection ya está activa.");
            return;
        }
        if (projectionStartInProgress) {
            Log.w("CameraService", "Inicio duplicado de MediaProjection ignorado.");
            return;
        }
        projectionStartInProgress = true;

        setRuntimeFlag(PREF_SCREEN_REQUESTED, true);
        MediaProjectionManager projectionManager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        try {
            if (projectionManager == null) {
                throw new IllegalStateException("MediaProjectionManager no disponible");
            }
            MediaProjection mediaProjection = projectionManager.getMediaProjection(resultCode, data);
            if (mediaProjection == null) {
                throw new IllegalStateException("Android devolvió una sesión MediaProjection nula");
            }

            this.activeMediaProjection = mediaProjection;
            mediaProjection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    boolean wasCurrent;
                    synchronized (CameraService.this) {
                        wasCurrent = activeMediaProjection == mediaProjection;
                        if (wasCurrent) {
                            activeMediaProjection = null;
                            if (screenCaptureController != null) {
                                screenCaptureController.release();
                                screenCaptureController = null;
                            }
                            projectionStartInProgress = false;
                        }
                    }
                    // Un callback antiguo o provocado por detenerProyeccionPantalla()
                    // no debe borrar ni notificar sobre una sesión posterior.
                    if (wasCurrent && !serviceDestroying
                            && isScreenCaptureRequested(CameraService.this)) {
                        reportCoreState("capture", "WAITING_PERMISSION", "PROJECTION_REAUTH_REQUIRED");
                        mostrarNotificacionSolicitudProyeccion();
                    }
                }
            }, backgroundHandler);

            screenCaptureController = new ScreenCaptureController(this, mediaProjection, webServer);
            screenCaptureController.start();
            projectionStartInProgress = false;
            boolean running = screenCaptureController.isRunning();
            reportCoreState("capture", running ? "RUNNING" : "ERROR",
                    running ? "SCREEN_CAPTURE_STARTED" : "SCREEN_CAPTURE_START_FAILED");
            Log.i("CameraService", running
                    ? "Nueva sesión de MediaProjection iniciada correctamente."
                    : "MediaProjection obtenida, pero ScreenCaptureController no inició.");
            if (!running) {
                setRuntimeFlag(PREF_SCREEN_REQUESTED, false);
                screenCaptureController.release();
                screenCaptureController = null;
                activeMediaProjection = null;
                try { mediaProjection.stop(); } catch (Throwable ignored) {}
            }
        } catch (Throwable error) {
            projectionStartInProgress = false;
            setRuntimeFlag(PREF_SCREEN_REQUESTED, false);
            activeMediaProjection = null;
            screenCaptureController = null;
            reportCoreState("capture", "ERROR", "PROJECTION_START_FAILED");
            Log.e("CameraService", "No se pudo iniciar MediaProjection", error);
            mostrarNotificacionSolicitudProyeccion();
        }
    }

    public synchronized MediaProjection getMediaProjection() {
        return this.activeMediaProjection;
    }

    public synchronized void detenerProyeccionPantalla() {
        setRuntimeFlag(PREF_SCREEN_REQUESTED, false);
        projectionLaunchPending = false;
        projectionStartInProgress = false;

        ScreenCaptureController controller = screenCaptureController;
        MediaProjection projection = activeMediaProjection;
        // Invalidar las referencias antes de stop(): onStop() puede llegar
        // después y no debe confundir una detención voluntaria con una caída.
        screenCaptureController = null;
        activeMediaProjection = null;

        if (controller != null) {
            try { controller.release(); } catch (Throwable error) {
                Log.w("CameraService", "Error liberando ScreenCaptureController", error);
            }
        }
        if (projection != null) {
            try { projection.stop(); } catch (Throwable error) {
                Log.w("CameraService", "Error deteniendo MediaProjection", error);
            }
        }

        actualizarNotificacionYServicio(false);
        reportCoreState("capture", "STOPPED", "SCREEN_CAPTURE_STOPPED");
        Log.i("CameraService", "Proyección de pantalla detenida y recursos liberados por completo.");
    }

    // ================= CÁMARA =================

    public synchronized void iniciarCamara() {
        if (camaraActiva || camaraAbriendo) return;
        cameraAwaitingUserAction = false;
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            cameraAwaitingUserAction = true;
            reportCoreState("camera", "WAITING_PERMISSION", "CAMERA_PERMISSION_REQUIRED");
            Log.w("CameraService", "Permiso de cámara no concedido");
            return;
        }
        setRuntimeFlag(PREF_CAMERA_REQUESTED, true);

        // Promover el tipo del foreground service antes de tocar Camera2.
        // Si Android no permite CAMERA en segundo plano, la llamada cae al tipo
        // especial y openCamera gestionará el estado WAITING_USER.
        actualizarNotificacionYServicio(
                screenCaptureController != null && screenCaptureController.isRunning());

        if (backgroundHandler == null) {
            Log.w("CameraService", "backgroundHandler nulo, no se puede iniciar cámara");
            return;
        }

        liberarRecursosCamara();

        camaraAbriendo = true;
        detencionVoluntaria = false;
        final int generacion = ++camaraGeneracion;

        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            camaraAbriendo = false;
            programarReintentoCamara();
            return;
        }

        try {
            imageReaderCamera = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2);
            imageReaderCamera.setOnImageAvailableListener(reader -> {
                Image img = null;
                try {
                    img = reader.acquireLatestImage();
                    if (img != null) {
                        long now = android.os.SystemClock.elapsedRealtimeNanos();
                        if (now - lastCameraFrameNanos < 66_666_667L) return;
                        lastCameraFrameNanos = now;
                        ByteBuffer buffer = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.get(bytes);
                        if (webServer != null) {
                            webServer.actualizarFrameCamara(bytes);
                        }
                    }
                } catch (Exception e) {
                    Log.e("CameraService", "Error frame cámara", e);
                } finally {
                    if (img != null) img.close();
                }
            }, backgroundHandler);

            manager.openCamera(selectedCameraId, new CameraDevice.StateCallback() {

                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    if (generacion != camaraGeneracion) {
                        try { camera.close(); } catch (Exception ignored) {}
                        return;
                    }
                    cameraDevice = camera;
                    camaraAbriendo = false;
                    camaraActiva = true;
                    reintentosCamara = 0;
                    modoLentoCamara = false;
                    crearSesionCapturaCamara(generacion);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());
                    Log.i("CameraService", "Cámara abierta (id=" + selectedCameraId + ")");
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    try { camera.close(); } catch (Exception ignored) {}
                    if (generacion != camaraGeneracion) return;

                    Log.w("CameraService", "Cámara desconectada, se intentará recuperar");
                    if (cameraDevice == camera) cameraDevice = null;
                    limpiarSesion();
                    camaraActiva = false;
                    camaraAbriendo = false;
                    if (webServer != null) webServer.actualizarFrameCamara(null);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());
                    programarReintentoCamara();
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    Log.e("CameraService", "onError cámara: " + descripcionErrorCamara(error));
                    try { camera.close(); } catch (Exception ignored) {}
                    if (generacion != camaraGeneracion) return;

                    if (cameraDevice == camera) cameraDevice = null;
                    limpiarSesion();
                    camaraActiva = false;
                    camaraAbriendo = false;
                    if (webServer != null) webServer.actualizarFrameCamara(null);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());

                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) {
                        cameraAwaitingUserAction = true;
                        reportCoreState("camera", "WAITING_USER", "CAMERA_DISABLED_BY_POLICY");
                        Log.w("CameraService", "Cámara deshabilitada por política. No se reintentará automáticamente.");
                        return;
                    }
                    programarReintentoCamara();
                }
            }, backgroundHandler);

        } catch (SecurityException e) {
            Log.e("CameraService", "Android bloqueó el acceso a cámara en segundo plano; requiere volver a la app visible.", e);
            camaraAbriendo = false;
            camaraActiva = false;
            cameraAwaitingUserAction = true;
            liberarRecursosCamara();
            reportCoreState("camera", "WAITING_USER", "CAMERA_REAUTH_REQUIRED");
            actualizarNotificacionYServicio(false);
        } catch (Exception e) {
            Log.e("CameraService", "Error abriendo cámara: " + e.getMessage(), e);
            camaraAbriendo = false;
            camaraActiva = false;
            liberarRecursosCamara();
            programarReintentoCamara();
        }
    }

    private void crearSesionCapturaCamara(int generacion) {
        if (cameraDevice == null || imageReaderCamera == null) return;

        try {
            Surface surface = imageReaderCamera.getSurface();
            CaptureRequest.Builder builder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(surface);

            // Si el sensor ofrece 15 FPS, preferir ese rango para bajar carga
            // térmica/CPU; si no, el limitador del callback mantiene 15 FPS de salida.
            try {
                CameraManager cameraManager =
                        (CameraManager) getSystemService(Context.CAMERA_SERVICE);
                if (cameraManager != null) {
                    CameraCharacteristics characteristics =
                            cameraManager.getCameraCharacteristics(selectedCameraId);
                    Range<Integer>[] ranges = characteristics.get(
                            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                    Range<Integer> selectedRange = null;
                    if (ranges != null) {
                        for (Range<Integer> range : ranges) {
                            if (range.getUpper() <= 15
                                    && (selectedRange == null
                                    || range.getUpper() > selectedRange.getUpper())) {
                                selectedRange = range;
                            }
                        }
                    }
                    if (selectedRange != null) {
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange);
                    }
                }
            } catch (Throwable fpsError) {
                Log.d("CameraService", "Se conserva el FPS automático del sensor", fpsError);
            }

            cameraDevice.createCaptureSession(Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {

                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if (generacion != camaraGeneracion) {
                        try { session.close(); } catch (Exception ignored) {}
                        return;
                    }
                    captureSession = session;
                    try {
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler);
                        Log.i("CameraService", "Sesión cámara configurada OK");
                    } catch (Exception e) {
                        Log.e("CameraService", "setRepeatingRequest falló: " + e.getMessage(), e);
                        try { session.close(); } catch (Exception ignored) {}
                        captureSession = null;
                        camaraActiva = false;
                        if (webServer != null) webServer.actualizarFrameCamara(null);
                        actualizarNotificacionYServicio(
                                screenCaptureController != null && screenCaptureController.isRunning());
                        programarReintentoCamara();
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    Log.e("CameraService", "onConfigureFailed: configuración de sesión fallida");
                    try { session.close(); } catch (Exception ignored) {}
                    if (generacion != camaraGeneracion) return;

                    captureSession = null;
                    camaraActiva = false;
                    if (webServer != null) webServer.actualizarFrameCamara(null);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());
                    programarReintentoCamara();
                }
            }, backgroundHandler);

        } catch (Exception e) {
            Log.e("CameraService", "Error creando sesión cámara: " + e.getMessage(), e);
            captureSession = null;
            camaraActiva = false;
            programarReintentoCamara();
        }
    }

    private void limpiarSesion() {
        try {
            if (captureSession != null) captureSession.close();
        } catch (Exception ignored) {}
        captureSession = null;
    }

    private void liberarRecursosCamara() {
        limpiarSesion();
        try {
            if (cameraDevice != null) cameraDevice.close();
        } catch (Exception ignored) {}
        cameraDevice = null;
        try {
            if (imageReaderCamera != null) imageReaderCamera.close();
        } catch (Exception ignored) {}
        imageReaderCamera = null;
    }

    private void programarReintentoCamara() {
        if (detencionVoluntaria || cameraAwaitingUserAction || backgroundHandler == null) return;

        final long delay;
        if (reintentosCamara < MAX_REINTENTOS_CAMARA) {
            reintentosCamara++;
            delay = Math.min(
                    DELAY_REINTENTO_BASE_MS * (1L << (reintentosCamara - 1)),
                    DELAY_REINTENTO_MAX_MS);
            Log.i("CameraService", "Reintento rápido #" + reintentosCamara + " en " + delay + "ms");
        } else {
            if (!modoLentoCamara) {
                modoLentoCamara = true;
                Log.w("CameraService", "Cámara: entrando en modo lento (" + DELAY_MODO_LENTO_MS + "ms)");
            }
            delay = DELAY_MODO_LENTO_MS;
            Log.i("CameraService", "Reintento lento en " + delay + "ms");
        }

        backgroundHandler.postDelayed(() -> {
            if (!detencionVoluntaria && !camaraActiva && !camaraAbriendo) {
                iniciarCamara();
            }
        }, delay);
    }

    private String descripcionErrorCamara(int error) {
        switch (error) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                return "ERROR_CAMERA_IN_USE (otra app tiene la cámara)";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return "ERROR_MAX_CAMERAS_IN_USE (demasiadas cámaras abiertas)";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                return "ERROR_CAMERA_DISABLED (bloqueada por política)";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                return "ERROR_CAMERA_DEVICE (fallo fatal del dispositivo)";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return "ERROR_CAMERA_SERVICE (fallo del servicio de cámara)";
            default:
                return "ERROR_DESCONOCIDO(" + error + ")";
        }
    }

    public synchronized void detenerCamara() {
        setRuntimeFlag(PREF_CAMERA_REQUESTED, false);
        detenerCamaraInterno();
    }

    private synchronized void detenerCamaraInterno() {
        detencionVoluntaria = true;
        camaraGeneracion++;
        camaraAbriendo = false;
        camaraActiva = false;
        reintentosCamara = 0;
        modoLentoCamara = false;

        liberarRecursosCamara();

        if (webServer != null) {
            webServer.actualizarFrameCamara(null);
        }
        if (!serviceDestroying) {
            actualizarNotificacionYServicio(
                    screenCaptureController != null && screenCaptureController.isRunning());
        }
        Log.i("CameraService", "Cámara detenida y recursos liberados");
    }

    public synchronized void alternarCamara() {
        boolean estabaActiva = camaraActiva;
        detenerCamara();
        selectedCameraId = "0".equals(selectedCameraId) ? "1" : "0";
        if (estabaActiva) iniciarCamara();
    }

    public String obtenerIpReal() {
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements();) {
                NetworkInterface intf = en.nextElement();
                for (Enumeration<InetAddress> enumIpAddr = intf.getInetAddresses(); enumIpAddr.hasMoreElements();) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress() && inetAddress.getAddress().length == 4) {
                        return inetAddress.getHostAddress();
                    }
                }
            }
        } catch (Exception ex) {
            Log.e("CameraService", "Error obteniendo IP: " + ex.getMessage());
        }
        return "127.0.0.1";
    }

    private void mostrarToastEnUI(String mensaje) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(getApplicationContext(), mensaje, Toast.LENGTH_LONG).show());
    }

    @Override
    public void onDestroy() {
        serviceDestroying = true;
        reportCoreState("camera", "STOPPING", "CAMERA_SERVICE_STOPPING");
        // No borrar la intención persistida al destruirse el servicio: permite
        // distinguir una caída inesperada de una orden explícita de apagado.
        detenerCamaraInterno();
        projectionLaunchPending = false;
        projectionStartInProgress = false;
        MediaProjection projectionToStop = activeMediaProjection;
        activeMediaProjection = null;
        if (screenCaptureController != null) {
            screenCaptureController.release();
            screenCaptureController = null;
        }
        if (projectionToStop != null) {
            try { projectionToStop.stop(); } catch (Exception ignored) {}
        }
        reportCoreState("camera", "STOPPED", "CAMERA_SERVICE_STOPPED");

        WebServerManager.detachCameraService(this);
        webServer = null;

        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (backgroundThread != null) backgroundThread.quitSafely();

        synchronized (CameraService.class) {
            if (instance == this) {
                instance = null;
            }
        }

        super.onDestroy();
    }

    private void reportCoreState(String key, String state, String event) {
        PruxCore core = PruxCore.get();
        if (core != null) {
            core.setState(key, state);
            core.publish(event, "CameraService", null);
        }
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                NotificationChannel serviceChannel = new NotificationChannel(
                        CHANNEL_ID, "Camera Service Channel", NotificationManager.IMPORTANCE_LOW);

                NotificationChannel projChannel = new NotificationChannel(
                        PROJECTION_CHANNEL_ID, "Solicitudes de Pantalla", NotificationManager.IMPORTANCE_HIGH);
                projChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

                manager.createNotificationChannel(serviceChannel);
                manager.createNotificationChannel(projChannel);
            }
        }
    }
}
