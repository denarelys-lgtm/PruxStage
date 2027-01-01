package com.example.detectcamera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

public final class ScreenCaptureController {

    private static final String TAG = "ScreenCapture";
    private static final String DISPLAY_NAME = "Prux-WebServer-Display";

    private static final int MAX_WIDTH = 1280;
    private static final int JPEG_QUALITY = 50;
    private static final long MIN_FRAME_INTERVAL_NS = 66_666_667L; // 15 FPS máximo

    private final Context context;
    private final WebServer webServer;
    private final MediaProjection mediaProjection;

    private HandlerThread captureThread;
    private Handler captureHandler;

    private ImageReader imageReader;
    private VirtualDisplay virtualDisplay;

    private MediaProjection.Callback projectionCallback;

    // Recursos reutilizados en el único hilo de captura para reducir GC y picos de RAM.
    private Bitmap fullBitmapReusable;
    private Bitmap cleanBitmapReusable;
    private Canvas cropCanvas;
    private Paint cropPaint;
    private Rect sourceRect;
    private Rect destinationRect;
    private final ByteArrayOutputStream jpegBuffer = new ByteArrayOutputStream(64 * 1024);
    private long lastFrameNanos;

    private int width;
    private int height;
    private int densityDpi;

    private volatile boolean released;
    private volatile boolean projectionStopped;
    // Consumidor opcional: nunca crea otra sesión de MediaProjection.
    private volatile PruxWebRtcCapturer webRtcCapturer;

    public ScreenCaptureController(
            Context context,
            MediaProjection mediaProjection,
            WebServer webServer) {

        this.context = context.getApplicationContext();
        this.mediaProjection = mediaProjection;
        this.webServer = webServer;
    }

    public synchronized void start() {
        if (released || projectionStopped ||
                mediaProjection == null ||
                virtualDisplay != null) {
            return;
        }

        try {
            readDisplayMetrics();
            createCaptureThread();
            registerProjectionCallback();
            createImageReader();
            createVirtualDisplay();
        } catch (Throwable t) {
            Log.e(TAG, "Error iniciando captura", t);
            release();
        }
    }

    private void readDisplayMetrics() {
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        width = Math.max(1, metrics.widthPixels);
        height = Math.max(1, metrics.heightPixels);
        densityDpi = Math.max(1, metrics.densityDpi);

        if (width > MAX_WIDTH) {
            int originalWidth = width;
            width = MAX_WIDTH;
            height = Math.max(1, Math.round(height * (width / (float) originalWidth)));
        }
    }

    private void createCaptureThread() {
        captureThread = new HandlerThread("PruxScreenCapture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
    }

    private void registerProjectionCallback() {
        projectionCallback = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                Log.w(TAG, "MediaProjection detenida");
                projectionStopped = true;
                release();
            }
        };
        mediaProjection.registerCallback(projectionCallback, captureHandler);
    }

    private void createImageReader() {
        imageReader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                2
        );
        imageReader.setOnImageAvailableListener(this::onImageAvailable, captureHandler);
    }

    private void createVirtualDisplay() {
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;

        Surface outputSurface = imageReader.getSurface();

        if (outputSurface == null || !outputSurface.isValid()) {
            throw new IllegalStateException("Surface de captura no válida");
        }

        virtualDisplay = mediaProjection.createVirtualDisplay(
                DISPLAY_NAME,
                width,
                height,
                densityDpi,
                flags,
                outputSurface,
                null,
                captureHandler
        );

        if (virtualDisplay == null) {
            throw new IllegalStateException("No se pudo crear VirtualDisplay");
        }
    }

    private void onImageAvailable(ImageReader reader) {
        if (released || projectionStopped) return;

        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;

            long now = System.nanoTime();
            if (now - lastFrameNanos < MIN_FRAME_INTERVAL_NS) return;
            lastFrameNanos = now;

            if (released || projectionStopped) return;

            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) return;

            Image.Plane plane = planes[0];
            ByteBuffer buffer = plane.getBuffer();
            if (buffer == null) return;

            int imageWidth = image.getWidth();
            int imageHeight = image.getHeight();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();

            if (imageWidth <= 0 || imageHeight <= 0 ||
                    pixelStride <= 0 || rowStride <= 0) return;

            long minimumRowBytes = (long) pixelStride * imageWidth;
            if (rowStride < minimumRowBytes) {
                Log.w(TAG, "RowStride inválido");
                return;
            }

            int rowPadding = rowStride - (int) minimumRowBytes;
            int bitmapWidth = imageWidth + rowPadding / pixelStride;
            long requiredBytes = (long) bitmapWidth * imageHeight * 4L;
            if (requiredBytes <= 0 || requiredBytes > Integer.MAX_VALUE) return;

            ByteBuffer safeBuffer = buffer.duplicate();
            safeBuffer.rewind();
            if (safeBuffer.remaining() < requiredBytes) {
                Log.w(TAG, "Buffer insuficiente: disponible=" +
                        safeBuffer.remaining() + " requerido=" + requiredBytes);
                return;
            }
            safeBuffer.limit((int) requiredBytes);

            // WebRTC consume el mismo frame del ImageReader; se invoca antes de
            // que Bitmap.copyPixelsFromBuffer avance la posición del buffer.
            PruxWebRtcCapturer capturer = webRtcCapturer;
            if (capturer != null && !released && !projectionStopped) {
                capturer.onRgbaFrame(safeBuffer.asReadOnlyBuffer(), imageWidth, imageHeight,
                        rowStride, pixelStride, image.getTimestamp());
            }

            ensureReusableBitmaps(bitmapWidth, imageWidth, imageHeight);
            if (released || projectionStopped) return;

            fullBitmapReusable.copyPixelsFromBuffer(safeBuffer);

            // Recorta el padding de las filas sin crear un Bitmap nuevo por fotograma.
            cropCanvas.drawBitmap(fullBitmapReusable, sourceRect, destinationRect, cropPaint);

            jpegBuffer.reset();
            if (cleanBitmapReusable.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegBuffer)) {
                byte[] jpeg = jpegBuffer.toByteArray();
                if (jpeg.length > 0 && webServer != null &&
                        !released && !projectionStopped) {
                    webServer.actualizarFramePantalla(jpeg);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error procesando fotograma", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void ensureReusableBitmaps(int paddedWidth, int actualWidth, int actualHeight) {
        if (fullBitmapReusable != null
                && fullBitmapReusable.getWidth() == paddedWidth
                && fullBitmapReusable.getHeight() == actualHeight
                && cleanBitmapReusable != null
                && cleanBitmapReusable.getWidth() == actualWidth
                && cleanBitmapReusable.getHeight() == actualHeight) {
            return;
        }

        recycleReusableBitmaps();

        fullBitmapReusable = Bitmap.createBitmap(
                paddedWidth, actualHeight, Bitmap.Config.ARGB_8888);
        cleanBitmapReusable = Bitmap.createBitmap(
                actualWidth, actualHeight, Bitmap.Config.ARGB_8888);

        cropCanvas = new Canvas(cleanBitmapReusable);
        cropPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        sourceRect = new Rect(0, 0, actualWidth, actualHeight);
        destinationRect = new Rect(0, 0, actualWidth, actualHeight);
    }

    private void recycleReusableBitmaps() {
        if (fullBitmapReusable != null) {
            try { fullBitmapReusable.recycle(); } catch (Throwable ignored) {}
            fullBitmapReusable = null;
        }
        if (cleanBitmapReusable != null) {
            try { cleanBitmapReusable.recycle(); } catch (Throwable ignored) {}
            cleanBitmapReusable = null;
        }
        cropCanvas = null;
        cropPaint = null;
        sourceRect = null;
        destinationRect = null;
    }

    public void setWebRtcCapturer(PruxWebRtcCapturer capturer) {
        this.webRtcCapturer = capturer;
    }

    public synchronized boolean isRunning() {
        return !released && !projectionStopped &&
                virtualDisplay != null &&
                imageReader != null &&
                captureThread != null &&
                captureThread.isAlive();
    }

    public synchronized void release() {
        if (released) return;
        released = true;
        webRtcCapturer = null;

        try {
            if (virtualDisplay != null) {
                virtualDisplay.setSurface(null);
                virtualDisplay.release();
                virtualDisplay = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error liberando VirtualDisplay", t);
        }

        Handler handler = captureHandler;
        HandlerThread thread = captureThread;

        if (handler == null || thread == null) {
            cleanupResources();
            return;
        }

        if (Looper.myLooper() == thread.getLooper()) {
            cleanupResources();
        } else {
            boolean posted = handler.post(this::cleanupResources);
            if (!posted) {
                Log.w(TAG, "Hilo de captura ya no acepta tareas; liberando en el hilo actual");
                cleanupResources();
            }
        }
    }

    private synchronized void cleanupResources() {
        recycleReusableBitmaps();
        jpegBuffer.reset();
        try {
            if (imageReader != null) {
                imageReader.setOnImageAvailableListener(null, null);
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error cerrando ImageReader", t);
        }

        try {
            if (projectionCallback != null && mediaProjection != null) {
                mediaProjection.unregisterCallback(projectionCallback);
                projectionCallback = null;
            }
        } catch (Throwable ignored) {}

        try {
            if (captureThread != null) {
                HandlerThread thread = captureThread;
                captureThread = null;
                captureHandler = null;
                thread.quitSafely();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error cerrando hilo de captura", t);
        }

        Log.i(TAG, "Recursos de captura liberados");
    }
}
