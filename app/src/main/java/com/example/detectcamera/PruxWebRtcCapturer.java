package com.example.detectcamera;

import android.content.Context;
import android.util.Log;

import org.webrtc.CapturerObserver;
import org.webrtc.JavaI420Buffer;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Puente de captura WebRTC alimentado por los frames RGBA del ImageReader
 * que ya pertenece a ScreenCaptureController.
 *
 * No crea MediaProjection, Surface ni VirtualDisplay adicionales.
 * La conversión se hace sin retener el Image de Android: el frame I420
 * queda en propiedad de WebRTC y se libera mediante VideoFrame.release().
 */
public final class PruxWebRtcCapturer implements VideoCapturer {
    private static final String TAG = "PruxWebRtcCapturer";
    private static final long MIN_FRAME_INTERVAL_NS = 33_333_333L;

    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private volatile CapturerObserver observer;
    private volatile boolean started;
    private volatile long lastFrameNs;

    @Override
    public void initialize(SurfaceTextureHelper surfaceTextureHelper,
                           Context context,
                           CapturerObserver capturerObserver) {
        if (disposed.get()) throw new IllegalStateException("Capturer ya liberado");
        observer = capturerObserver;
    }

    @Override
    public synchronized void startCapture(int width, int height, int framerate) {
        if (disposed.get()) return;
        started = true;
        lastFrameNs = 0L;
        CapturerObserver current = observer;
        if (current != null) current.onCapturerStarted(true);
    }

    @Override
    public synchronized void stopCapture() {
        if (!started) return;
        started = false;
        CapturerObserver current = observer;
        if (current != null) current.onCapturerStopped();
    }

    @Override
    public void changeCaptureFormat(int width, int height, int framerate) {
    }

    @Override
    public synchronized void dispose() {
        if (!disposed.compareAndSet(false, true)) return;
        stopCapture();
        observer = null;
    }

    @Override
    public boolean isScreencast() {
        return true;
    }

    /**
     * Consume el buffer RGBA mientras el ImageReader sigue abierto.
     * pixelStride/rowStride se respetan para dispositivos con padding.
     */
    public synchronized void onRgbaFrame(ByteBuffer rgba, int frameWidth, int frameHeight,
                            int rowStride, int pixelStride, long timestampNs) {
        CapturerObserver current = observer;
        if (!started || disposed.get() || current == null || rgba == null) return;
        if (frameWidth <= 0 || frameHeight <= 0 || rowStride <= 0 || pixelStride < 4) return;

        long now = timestampNs > 0 ? timestampNs : System.nanoTime();
        if (lastFrameNs != 0L && now - lastFrameNs < MIN_FRAME_INTERVAL_NS) return;
        lastFrameNs = now;

        JavaI420Buffer i420 = null;
        VideoFrame frame = null;
        try {
            i420 = JavaI420Buffer.allocate(frameWidth, frameHeight);
            ByteBuffer src = rgba.duplicate();
            ByteBuffer y = i420.getDataY();
            ByteBuffer u = i420.getDataU();
            ByteBuffer v = i420.getDataV();
            int yStride = i420.getStrideY();
            int uStride = i420.getStrideU();
            int vStride = i420.getStrideV();

            for (int row = 0; row < frameHeight; row++) {
                int sourceRow = row * rowStride;
                for (int col = 0; col < frameWidth; col++) {
                    int p = sourceRow + col * pixelStride;
                    if (p < 0 || p + 2 >= src.limit()) continue;
                    int r = src.get(p) & 0xff;
                    int g = src.get(p + 1) & 0xff;
                    int b = src.get(p + 2) & 0xff;
                    int yy = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                    y.put(row * yStride + col, (byte) clamp(yy));
                }
            }

            // El submuestreo 4:2:0 promedia el bloque 2x2. Esto reduce
            // aliasing de color frente a tomar únicamente el píxel superior.
            for (int row = 0; row < (frameHeight + 1) / 2; row++) {
                for (int col = 0; col < (frameWidth + 1) / 2; col++) {
                    int sumR = 0, sumG = 0, sumB = 0, samples = 0;
                    for (int dy = 0; dy < 2; dy++) {
                        int yPos = row * 2 + dy;
                        if (yPos >= frameHeight) continue;
                        int sourceRow = yPos * rowStride;
                        for (int dx = 0; dx < 2; dx++) {
                            int xPos = col * 2 + dx;
                            if (xPos >= frameWidth) continue;
                            int p = sourceRow + xPos * pixelStride;
                            if (p < 0 || p + 2 >= src.limit()) continue;
                            sumR += src.get(p) & 0xff;
                            sumG += src.get(p + 1) & 0xff;
                            sumB += src.get(p + 2) & 0xff;
                            samples++;
                        }
                    }
                    if (samples == 0) continue;
                    int r = sumR / samples;
                    int g = sumG / samples;
                    int b = sumB / samples;
                    int uu = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int vv = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    u.put(row * uStride + col, (byte) clamp(uu));
                    v.put(row * vStride + col, (byte) clamp(vv));
                }
            }

            frame = new VideoFrame(i420, 0, now);
            i420 = null; // VideoFrame owns the buffer reference.
            current.onFrameCaptured(frame);
        } catch (Throwable t) {
            Log.e(TAG, "No se pudo convertir frame RGBA a I420", t);
        } finally {
            if (frame != null) frame.release();
            if (i420 != null) i420.release();
        }
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }
}
