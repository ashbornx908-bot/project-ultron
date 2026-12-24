package com.projectultron.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Collections;

/**
 * Lightweight Camera2 JPEG frame streamer for Gemini Live Camera Share (v6.6.0).
 * Captures compact ~640x480 JPEGs into ImageReader (no SurfaceView/WebView Z-order issues),
 * supports front/rear flip, torch toggle, smooth UI preview, and ~1 fps live frame upload.
 */
public final class LiveCameraStreamer {
    public interface FrameCallback {
        void onFrame(byte[] jpegBytes, String previewDataUrl, boolean sendToModel);
        void onError(String message);
    }

    private final Context ctx;
    private final FrameCallback callback;

    private HandlerThread thread;
    private Handler bgHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest.Builder reqBuilder;

    private boolean running = false;
    private boolean useFront = false;
    private boolean torchOn = false;
    private long lastPreviewMs = 0L;
    private long lastSendMs = 0L;
    private int sensorOrientation = 90;

    public LiveCameraStreamer(Context ctx, FrameCallback callback) {
        this.ctx = ctx.getApplicationContext();
        this.callback = callback;
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isFront() {
        return useFront;
    }

    public boolean isTorchOn() {
        return torchOn;
    }

    public synchronized void start(boolean front) {
        stop();
        useFront = front;
        torchOn = false;
        running = true;

        thread = new HandlerThread("ultron-live-cam");
        thread.start();
        bgHandler = new Handler(thread.getLooper());

        bgHandler.post(this::openCameraInternal);
    }

    public synchronized void flipCamera() {
        if (!running) return;
        start(!useFront);
    }

    public synchronized boolean toggleTorch() {
        if (!running || useFront || reqBuilder == null || session == null) return false;
        torchOn = !torchOn;
        try {
            reqBuilder.set(CaptureRequest.FLASH_MODE,
                torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler);
        } catch (Exception e) {
            torchOn = false;
            return false;
        }
        return torchOn;
    }

    public synchronized void stop() {
        running = false;
        torchOn = false;
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        session = null;
        try { if (cameraDevice != null) cameraDevice.close(); } catch (Exception ignored) {}
        cameraDevice = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        reader = null;
        reqBuilder = null;
        if (thread != null) {
            try { thread.quitSafely(); } catch (Exception ignored) {}
            thread = null;
        }
        bgHandler = null;
    }

    @SuppressWarnings("MissingPermission")
    private void openCameraInternal() {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                if (callback != null) callback.onError("Camera service unavailable.");
                return;
            }
            String targetId = null;
            int wantedLens = useFront ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer lens = cc.get(CameraCharacteristics.LENS_FACING);
                if (lens != null && lens == wantedLens) {
                    targetId = id;
                    Integer ori = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    sensorOrientation = ori != null ? ori : 90;
                    break;
                }
            }
            if (targetId == null) {
                String[] list = cm.getCameraIdList();
                if (list.length == 0) {
                    if (callback != null) callback.onError("No cameras found on this device.");
                    return;
                }
                targetId = list[0];
            }

            reader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2);
            reader.setOnImageAvailableListener(this::handleImageAvailable, bgHandler);

            cm.openCamera(targetId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice cam) {
                    if (!running) { cam.close(); return; }
                    cameraDevice = cam;
                    createPreviewSession();
                }

                @Override
                public void onDisconnected(CameraDevice cam) {
                    cam.close();
                    if (cameraDevice == cam) cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice cam, int error) {
                    cam.close();
                    if (cameraDevice == cam) cameraDevice = null;
                    if (callback != null) callback.onError("Camera error code " + error);
                }
            }, bgHandler);
        } catch (Exception e) {
            if (callback != null) callback.onError("Camera failed: " + e.getMessage());
        }
    }

    private void createPreviewSession() {
        try {
            if (cameraDevice == null || reader == null) return;
            reqBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            reqBuilder.addTarget(reader.getSurface());
            reqBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            reqBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            reqBuilder.set(CaptureRequest.JPEG_QUALITY, (byte) 65);
            cameraDevice.createCaptureSession(Collections.singletonList(reader.getSurface()),
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession s) {
                        if (!running || cameraDevice == null) return;
                        session = s;
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler);
                        } catch (Exception e) {
                            if (callback != null) callback.onError("Camera capture failed: " + e.getMessage());
                        }
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession s) {
                        if (callback != null) callback.onError("Camera session configure failed.");
                    }
                }, bgHandler);
        } catch (Exception e) {
            if (callback != null) callback.onError("Camera session error: " + e.getMessage());
        }
    }

    private void handleImageAvailable(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null || !running) return;
            long now = System.currentTimeMillis();
            boolean wantPreview = (now - lastPreviewMs) >= 420L;
            boolean wantSend = (now - lastSendMs) >= 1050L;
            if (!wantPreview && !wantSend) return;

            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            byte[] raw = new byte[buf.remaining()];
            buf.get(raw);

            byte[] oriented = rotateJpegIfNeeded(raw, sensorOrientation, useFront);
            if (wantPreview) lastPreviewMs = now;
            if (wantSend) lastSendMs = now;

            String dataUrl = wantPreview
                ? "data:image/jpeg;base64," + Base64.encodeToString(oriented, Base64.NO_WRAP)
                : "";
            if (callback != null) callback.onFrame(oriented, dataUrl, wantSend);
        } catch (Exception ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    private static byte[] rotateJpegIfNeeded(byte[] jpeg, int degrees, boolean mirror) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
            if (bmp == null) return jpeg;
            int w = bmp.getWidth(), h = bmp.getHeight();
            Matrix m = new Matrix();
            if (degrees != 0) m.postRotate(degrees);
            if (mirror) m.postScale(-1f, 1f);
            float maxSide = 640f;
            float scale = Math.min(1f, maxSide / Math.max(w, h));
            if (scale < 1f) m.postScale(scale, scale);
            Bitmap out = Bitmap.createBitmap(bmp, 0, 0, w, h, m, true);
            if (out != bmp) bmp.recycle();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 68, baos);
            out.recycle();
            return baos.toByteArray();
        } catch (Exception e) {
            return jpeg;
        }
    }
}
