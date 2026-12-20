package com.hkg.huddisplay;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import org.webrtc.EglBase;
import org.webrtc.EglRenderer;
import org.webrtc.GlRectDrawer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * TextureView-backed WebRTC video sink rendering Carrot Vision road H.264 frames
 * inside the HUD view stack so rounded-corner clipping, borderless edge dissolves,
 * and HWUI overlays composite cleanly without SurfaceView z-order artifacts.
 */
public final class CarrotVisionView extends TextureView
        implements TextureView.SurfaceTextureListener, VideoSink {

    private static final String TAG = "HudCarrotVision";

    public interface FrameListener {
        void onFirstFrame(int width, int height);
        void onFrameStats(int width, int height, double fps);
    }

    private final Object lock = new Object();
    private final EglRenderer eglRenderer;
    private volatile FrameListener frameListener;

    private boolean eglInitialized = false;
    private boolean surfaceCreated = false;
    private SurfaceTexture pendingSurface;
    private int viewWidth = 0;
    private int viewHeight = 0;

    private volatile boolean hasFrame = false;
    private volatile long lastFrameUptimeMs = 0L;
    private volatile int frameWidth = 0;
    private volatile int frameHeight = 0;
    private volatile double measuredFps = 0.0;

    private long fpsWinStartMs = 0L;
    private int fpsWinFrames = 0;
    private int lastLoggedW = 0;
    private int lastLoggedH = 0;

    public CarrotVisionView(Context context) {
        super(context);
        this.eglRenderer = new EglRenderer("CarrotVision");
        setOpaque(true);
        setSurfaceTextureListener(this);
    }

    public void setFrameListener(FrameListener listener) {
        this.frameListener = listener;
    }

    public void attachEgl(EglBase.Context sharedContext) {
        if (sharedContext == null) return;
        SurfaceTexture stToBind = null;
        int w, h;
        synchronized (lock) {
            if (eglInitialized) return;
            eglRenderer.init(sharedContext, EglBase.CONFIG_PLAIN, new GlRectDrawer());
            eglInitialized = true;
            w = viewWidth;
            h = viewHeight;
            if (w > 0 && h > 0) {
                eglRenderer.setLayoutAspectRatio((float) w / (float) h);
            }
            if (pendingSurface != null) {
                stToBind = pendingSurface;
                surfaceCreated = true;
            }
        }
        if (stToBind != null) {
            eglRenderer.createEglSurface(stToBind);
        }
    }

    public void releaseEgl() {
        boolean needRelease;
        synchronized (lock) {
            needRelease = eglInitialized;
            eglInitialized = false;
            surfaceCreated = false;
        }
        resetFrameState();
        if (needRelease) {
            try {
                eglRenderer.release();
            } catch (Throwable t) {
                Log.w(TAG, "EglRenderer release error", t);
            }
        }
    }

    public void clearVideo() {
        resetFrameState();
        synchronized (lock) {
            if (eglInitialized && surfaceCreated) {
                try {
                    eglRenderer.clearImage(0f, 0f, 0f, 1f);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void resetFrameState() {
        hasFrame = false;
        lastFrameUptimeMs = 0L;
        measuredFps = 0.0;
        fpsWinStartMs = 0L;
        fpsWinFrames = 0;
        frameWidth = 0;
        frameHeight = 0;
        lastLoggedW = 0;
        lastLoggedH = 0;
    }

    public boolean hasLiveFrame() {
        return hasFrame && lastFrameUptimeMs > 0L
                && (SystemClock.uptimeMillis() - lastFrameUptimeMs) < 3500L;
    }

    public long getLastFrameUptimeMs() {
        return lastFrameUptimeMs;
    }

    public int getFrameWidth() {
        return frameWidth;
    }

    public int getFrameHeight() {
        return frameHeight;
    }

    public double getMeasuredFps() {
        return hasLiveFrame() ? measuredFps : 0.0;
    }

    @Override
    public void onFrame(VideoFrame frame) {
        if (frame == null) return;
        boolean initialized;
        synchronized (lock) {
            initialized = eglInitialized;
        }
        if (!initialized) return;

        int rw = frame.getRotatedWidth();
        int rh = frame.getRotatedHeight();
        long now = SystemClock.uptimeMillis();
        boolean first = !hasFrame;
        hasFrame = true;
        lastFrameUptimeMs = now;
        frameWidth = rw;
        frameHeight = rh;

        if (fpsWinStartMs == 0L) {
            fpsWinStartMs = now;
            fpsWinFrames = 0;
        }
        fpsWinFrames++;
        long dt = now - fpsWinStartMs;
        double fpsReport = -1.0;
        if (dt >= 1500L) {
            measuredFps = (fpsWinFrames * 1000.0) / dt;
            fpsWinFrames = 0;
            fpsWinStartMs = now;
            fpsReport = measuredFps;
        }

        eglRenderer.onFrame(frame);

        FrameListener listener = this.frameListener;
        if (first || rw != lastLoggedW || rh != lastLoggedH) {
            lastLoggedW = rw;
            lastLoggedH = rh;
            Log.i(TAG, "Carrot Vision frame " + rw + "x" + rh + (first ? " (first)" : ""));
            if (listener != null) {
                listener.onFirstFrame(rw, rh);
            }
        } else if (fpsReport >= 0.0 && listener != null) {
            listener.onFrameStats(rw, rh, fpsReport);
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        boolean createNow;
        synchronized (lock) {
            pendingSurface = surface;
            viewWidth = width;
            viewHeight = height;
            createNow = eglInitialized;
            if (createNow) {
                surfaceCreated = true;
            }
        }
        if (createNow) {
            if (width > 0 && height > 0) {
                eglRenderer.setLayoutAspectRatio((float) width / (float) height);
            }
            eglRenderer.createEglSurface(surface);
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        boolean initialized;
        synchronized (lock) {
            viewWidth = width;
            viewHeight = height;
            initialized = eglInitialized;
        }
        if (initialized && width > 0 && height > 0) {
            eglRenderer.setLayoutAspectRatio((float) width / (float) height);
        }
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        boolean releaseNow;
        synchronized (lock) {
            if (pendingSurface == surface) {
                pendingSurface = null;
            }
            releaseNow = eglInitialized && surfaceCreated;
            surfaceCreated = false;
        }
        if (releaseNow) {
            final CountDownLatch latch = new CountDownLatch(1);
            try {
                eglRenderer.releaseEglSurface(latch::countDown);
                latch.await(1500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
            }
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        // No-op: frames are rendered directly on EglRenderer's thread.
    }
}
