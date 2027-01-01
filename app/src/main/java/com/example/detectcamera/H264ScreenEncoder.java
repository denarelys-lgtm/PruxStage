package com.example.detectcamera;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardware H.264 screen encoder.
 *
 * MediaProjection renders directly into the codec input Surface. No ImageReader,
 * Bitmap conversion or JPEG compression is performed on this path.
 *
 * The consumer owns transport/signalling (for example WebRTC) and receives
 * Annex-B access units through Listener. This class deliberately does not
 * replace the legacy MJPEG path until a transport is connected and validated.
 */
public final class H264ScreenEncoder {
    private static final String TAG = "PruxH264Encoder";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int IFRAME_INTERVAL_SECONDS = 2;
    private static final int DRAIN_TIMEOUT_US = 10_000;

    public interface Listener {
        void onCodecConfig(byte[] csd0, byte[] csd1);
        void onEncodedFrame(byte[] data, long presentationTimeUs, boolean keyFrame);
        void onEncoderError(Throwable error);
    }

    private final MediaProjection projection;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private MediaCodec codec;
    private Surface inputSurface;
    private VirtualDisplay virtualDisplay;
    private HandlerThread drainThread;
    private Handler drainHandler;
    private int width;
    private int height;
    private int densityDpi;
    private int bitrate;
    private int fps;

    public H264ScreenEncoder(MediaProjection projection, Listener listener,
                             int width, int height, int densityDpi,
                             int bitrate, int fps) {
        if (projection == null || listener == null) throw new IllegalArgumentException("projection/listener required");
        this.projection = projection;
        this.listener = listener;
        this.width = even(Math.max(2, width));
        this.height = even(Math.max(2, height));
        this.densityDpi = Math.max(1, densityDpi);
        this.bitrate = Math.max(250_000, bitrate);
        this.fps = Math.max(1, Math.min(30, fps));
    }

    private static int even(int value) { return (value & 1) == 0 ? value : value - 1; }

    public synchronized void start() throws Exception {
        if (released.get()) throw new IllegalStateException("Encoder ya liberado");
        if (running.get()) return;
        MediaCodec created = MediaCodec.createEncoderByType(MIME);
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_INTERVAL_SECONDS);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            }
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = created.createInputSurface();
            created.start();
            codec = created;

            drainThread = new HandlerThread("PruxH264Drain");
            drainThread.start();
            drainHandler = new Handler(drainThread.getLooper());

            virtualDisplay = projection.createVirtualDisplay(
                    "PRUX-H264",
                    width, height, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, drainHandler);
            if (virtualDisplay == null) throw new IllegalStateException("No se pudo crear VirtualDisplay H.264");

            running.set(true);
            drainHandler.post(this::drain);
            Log.i(TAG, "H.264 iniciado: " + width + "x" + height + " @" + fps
                    + "fps, bitrate=" + bitrate);
        } catch (Exception e) {
            try { created.stop(); } catch (Throwable ignored) {}
            try { created.release(); } catch (Throwable ignored) {}
            releaseSurfaceAndDisplay();
            throw e;
        }
    }


    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running.get()) {
            try {
                int index = codec.dequeueOutputBuffer(info, DRAIN_TIMEOUT_US);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat output = codec.getOutputFormat();
                    ByteBuffer c0 = output.getByteBuffer("csd-0");
                    ByteBuffer c1 = output.getByteBuffer("csd-1");
                    listener.onCodecConfig(copy(c0), copy(c1));
                } else if (index >= 0) {
                    try {
                        ByteBuffer output = codec.getOutputBuffer(index);
                        if (output != null && info.size > 0) {
                            ByteBuffer slice = output.duplicate();
                            slice.position(info.offset);
                            slice.limit(info.offset + info.size);
                            byte[] bytes = new byte[info.size];
                            slice.get(bytes);
                            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            listener.onEncodedFrame(bytes, info.presentationTimeUs, key);
                        }
                    } finally {
                        // A listener failure must never leak a MediaCodec output slot.
                        codec.releaseOutputBuffer(index, false);
                    }
                }
            } catch (Throwable t) {
                if (running.get()) {
                    Log.e(TAG, "Error drenando H.264", t);
                    running.set(false);
                    listener.onEncoderError(t);
                }
            }
        }
    }

    private static byte[] copy(ByteBuffer source) {
        if (source == null) return new byte[0];
        ByteBuffer duplicate = source.duplicate();
        byte[] result = new byte[duplicate.remaining()];
        duplicate.get(result);
        return result;
    }

    /** Adjusts bitrate without recreating MediaProjection or VirtualDisplay. */
    public synchronized boolean setBitrate(int bitsPerSecond) {
        if (!running.get() || codec == null) return false;
        int target = Math.max(250_000, Math.min(12_000_000, bitsPerSecond));
        try {
            android.os.Bundle parameters = new android.os.Bundle();
            parameters.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target);
            codec.setParameters(parameters);
            bitrate = target;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "El codec no aceptó el cambio de bitrate", t);
            return false;
        }
    }

    public boolean isRunning() { return running.get(); }

    public synchronized void release() {
        if (!released.compareAndSet(false, true)) return;
        running.set(false);

        // Let the drain loop leave dequeueOutputBuffer before releasing the codec.
        HandlerThread thread = drainThread;
        if (thread != null && Thread.currentThread() != thread) {
            try { thread.join(1500L); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        if (virtualDisplay != null) {
            try { virtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { virtualDisplay.release(); } catch (Throwable ignored) {}
            virtualDisplay = null;
        }
        if (drainThread != null) {
            try { drainThread.quitSafely(); } catch (Throwable ignored) {}
            drainThread = null;
            drainHandler = null;
        }
        if (codec != null) {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
            codec = null;
        }
        releaseSurfaceAndDisplay();
        Log.i(TAG, "Encoder H.264 liberado");
    }

    private void releaseSurfaceAndDisplay() {
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
        }
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Throwable ignored) {}
            virtualDisplay = null;
        }
    }
}
