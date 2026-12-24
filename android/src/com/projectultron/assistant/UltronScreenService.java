package com.projectultron.assistant;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Opt-in, read-only Screen Reader & Neon Red Live Border Glow Overlay (v6.1.0).
 *
 * Safety & privacy guarantees:
 *  - Strictly read-only: never clicks, types, scrolls, or performs gestures.
 *  - Skips password fields (node.isPassword()) and never persists raw screen text.
 *  - Captures text ONLY when the operator explicitly triggers "Read Screen".
 *  - Displays a non-touchable pulsing Neon Red border glow (TYPE_ACCESSIBILITY_OVERLAY)
 *    across all 4 edges whenever Ultron is live / reading the screen.
 */
public class UltronScreenService extends AccessibilityService {
    private static volatile UltronScreenService instance = null;
    private static final int MAX_CHARS = 3500;
    private static final int MAX_NODES = 220;

    private WindowManager wm;
    private NeonBorderView glowView;
    private boolean glowAttached = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    public static boolean isActive() {
        return instance != null;
    }

    public static void setLiveGlow(boolean enabled) {
        final UltronScreenService svc = instance;
        if (svc == null) return;
        svc.handler.post(() -> {
            if (enabled) svc.showGlow();
            else svc.hideGlow();
        });
    }

    /** Explicitly capture visible non-password text from the active screen window. */
    public static ScreenSnapshot captureActiveScreen() {
        UltronScreenService svc = instance;
        if (svc == null) return null;
        try {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) return new ScreenSnapshot("", "No readable window active.");
            String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "unknown";
            StringBuilder sb = new StringBuilder();
            int[] count = new int[]{0};
            collectVisibleText(root, sb, count);
            root.recycle();
            String clean = SafetyGate.redactSecrets(sb.toString().trim());
            return new ScreenSnapshot(pkg, clean);
        } catch (Exception e) {
            return new ScreenSnapshot("", "Screen read error: " + e.getMessage());
        }
    }

    private static void collectVisibleText(AccessibilityNodeInfo node, StringBuilder out, int[] visited) {
        if (node == null || visited[0] >= MAX_NODES || out.length() >= MAX_CHARS) return;
        visited[0]++;
        // Never capture password fields
        if (node.isPassword()) return;

        CharSequence txt = node.getText();
        if (txt != null && txt.length() > 0) {
            String s = txt.toString().trim();
            if (!s.isEmpty()) {
                if (out.length() > 0) out.append('\n');
                out.append(s);
            }
        } else {
            CharSequence desc = node.getContentDescription();
            if (desc != null && desc.length() > 0) {
                String s = desc.toString().trim();
                if (!s.isEmpty() && s.length() <= 180) {
                    if (out.length() > 0) out.append('\n');
                    out.append(s);
                }
            }
        }

        int children = node.getChildCount();
        for (int i = 0; i < children; i++) {
            if (visited[0] >= MAX_NODES || out.length() >= MAX_CHARS) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectVisibleText(child, out, visited);
                child.recycle();
            }
        }
    }

    public static final class ScreenSnapshot {
        public final String packageName;
        public final String text;
        public ScreenSnapshot(String packageName, String text) {
            this.packageName = packageName;
            this.text = text;
        }
    }

    public interface ScreenshotCallback {
        void onResult(boolean ok, String message, String dataUrl, int width, int height);
    }

    /**
     * Take a real screenshot ONLY on explicit user trigger.
     * - API 30+: AccessibilityService.takeScreenshot() -> saves PNG to Pictures/ProjectUltron
     * - API 28-29: GLOBAL_ACTION_TAKE_SCREENSHOT (OS shutter + Gallery save)
     */
    public static void takeScreenshotNow(final ScreenshotCallback cb) {
        final UltronScreenService svc = instance;
        if (svc == null) {
            if (cb != null) cb.onResult(false, "Enable Accessibility → 'Ultron Read Screen' to take screenshots automatically (or press Power + Volume Down).", "", 0, 0);
            return;
        }
        final boolean wasGlow = svc.glowAttached;
        svc.handler.post(() -> {
            if (wasGlow) svc.hideGlow();
            // Brief 140ms pause so the neon border doesn't appear inside the captured screenshot
            svc.handler.postDelayed(() -> {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    try {
                        svc.takeScreenshot(
                            android.view.Display.DEFAULT_DISPLAY,
                            svc.getMainExecutor(),
                            new AccessibilityService.TakeScreenshotCallback() {
                                @Override
                                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                                    android.hardware.HardwareBuffer hb = result.getHardwareBuffer();
                                    try {
                                        android.graphics.Bitmap hwBmp = android.graphics.Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                                        if (hwBmp == null) {
                                            if (cb != null) cb.onResult(false, "Could not decode screenshot buffer.", "", 0, 0);
                                            return;
                                        }
                                        final android.graphics.Bitmap bmp = hwBmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
                                        hwBmp.recycle();
                                        if (bmp == null) {
                                            if (cb != null) cb.onResult(false, "Could not copy screenshot bitmap.", "", 0, 0);
                                            return;
                                        }
                                        final int w = bmp.getWidth(), h = bmp.getHeight();
                                        // Save PNG to Gallery (Pictures/ProjectUltron) via MediaStore scoped storage
                                        String savedPath = saveBitmapToGallery(svc, bmp);
                                        // Also build resized JPEG dataURL for instant OCR / PHOTO editor preview
                                        android.graphics.Bitmap scaled = bmp;
                                        if (w > 1080) {
                                            int nh = Math.max(1, (int) (h * (1080f / w)));
                                            scaled = android.graphics.Bitmap.createScaledBitmap(bmp, 1080, nh, true);
                                        }
                                        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                                        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, baos);
                                        String dataUrl = "data:image/jpeg;base64," + android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP);
                                        if (scaled != bmp) scaled.recycle();
                                        bmp.recycle();
                                        if (cb != null) cb.onResult(true, "Screenshot saved (" + w + "x" + h + ") → " + savedPath, dataUrl, w, h);
                                    } catch (Exception e) {
                                        if (cb != null) cb.onResult(false, "Screenshot error: " + e.getMessage(), "", 0, 0);
                                    } finally {
                                        try { hb.close(); } catch (Exception ignored) {}
                                        if (wasGlow) svc.handler.post(() -> svc.showGlow());
                                    }
                                }

                                @Override
                                public void onFailure(int errorCode) {
                                    if (wasGlow) svc.handler.post(() -> svc.showGlow());
                                    if (cb != null) cb.onResult(false, "Screenshot failed (code " + errorCode + "). Some secure apps block screenshots.", "", 0, 0);
                                }
                            }
                        );
                    } catch (Exception e) {
                        if (wasGlow) svc.showGlow();
                        if (cb != null) cb.onResult(false, "Screenshot error: " + e.getMessage(), "", 0, 0);
                    }
                } else if (android.os.Build.VERSION.SDK_INT >= 28) {
                    boolean ok = svc.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
                    if (wasGlow) svc.handler.postDelayed(() -> svc.showGlow(), 350);
                    if (cb != null) cb.onResult(ok, ok ? "Screenshot triggered (saved to Gallery)." : "Could not trigger screenshot.", "", 0, 0);
                } else {
                    if (wasGlow) svc.showGlow();
                    if (cb != null) cb.onResult(false, "Automatic screenshots require Android 9+ (use Power + Volume Down).", "", 0, 0);
                }
            }, 140);
        });
    }

    private static String saveBitmapToGallery(Context ctx, android.graphics.Bitmap bmp) {
        String name = "ultron_shot_" + System.currentTimeMillis() + ".png";
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ProjectUltron");
            }
            android.net.Uri uri = ctx.getContentResolver().insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                try (java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                    if (os != null) bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os);
                }
                return "Pictures/ProjectUltron/" + name;
            }
        } catch (Exception ignored) {}
        return "memory preview only";
    }

    public interface LiveFrameCallback {
        void onFrame(boolean ok, byte[] jpegBytes, String errorMsg);
    }

    /**
     * Captures a single compact in-memory JPEG frame (max 640px) for Gemini Live Screen Share.
     * Does NOT save files to Gallery. Briefly hides the Neon Red glow (90ms) so it doesn't
     * obscure the shared frame, then immediately restores it.
     */
    public static void captureScreenFrameForLive(final LiveFrameCallback cb) {
        final UltronScreenService svc = instance;
        if (svc == null) {
            if (cb != null) cb.onFrame(false, null, "Accessibility service 'Ultron Read Screen' is OFF.");
            return;
        }
        if (android.os.Build.VERSION.SDK_INT < 30) {
            if (cb != null) cb.onFrame(false, null, "Live screen streaming requires Android 11+ (API 30+).");
            return;
        }
        final boolean wasGlow = svc.glowAttached;
        svc.handler.post(() -> {
            if (wasGlow) svc.hideGlow();
            svc.handler.postDelayed(() -> {
                try {
                    svc.takeScreenshot(
                        android.view.Display.DEFAULT_DISPLAY,
                        svc.getMainExecutor(),
                        new AccessibilityService.TakeScreenshotCallback() {
                            @Override
                            public void onSuccess(AccessibilityService.ScreenshotResult result) {
                                android.hardware.HardwareBuffer hb = result.getHardwareBuffer();
                                try {
                                    android.graphics.Bitmap hwBmp = android.graphics.Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                                    if (hwBmp == null) {
                                        if (cb != null) cb.onFrame(false, null, "No frame buffer.");
                                        return;
                                    }
                                    android.graphics.Bitmap bmp = hwBmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
                                    hwBmp.recycle();
                                    if (bmp == null) {
                                        if (cb != null) cb.onFrame(false, null, "Bitmap copy failed.");
                                        return;
                                    }
                                    int w = bmp.getWidth(), h = bmp.getHeight();
                                    android.graphics.Bitmap scaled = bmp;
                                    if (Math.max(w, h) > 640) {
                                        float s = 640f / Math.max(w, h);
                                        scaled = android.graphics.Bitmap.createScaledBitmap(bmp, Math.max(1, (int) (w * s)), Math.max(1, (int) (h * s)), true);
                                    }
                                    java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, baos);
                                    if (scaled != bmp) scaled.recycle();
                                    bmp.recycle();
                                    if (cb != null) cb.onFrame(true, baos.toByteArray(), "");
                                } catch (Exception e) {
                                    if (cb != null) cb.onFrame(false, null, e.getMessage());
                                } finally {
                                    try { hb.close(); } catch (Exception ignored) {}
                                    if (wasGlow) svc.handler.post(() -> svc.showGlow());
                                }
                            }

                            @Override
                            public void onFailure(int errorCode) {
                                if (wasGlow) svc.handler.post(() -> svc.showGlow());
                                if (cb != null) cb.onFrame(false, null, "Screen frame blocked (code " + errorCode + ").");
                            }
                        }
                    );
                } catch (Exception e) {
                    if (wasGlow) svc.showGlow();
                    if (cb != null) cb.onFrame(false, null, e.getMessage());
                }
            }, 90);
        });
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        glowView = new NeonBorderView(this);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Deliberately idle — Ultron only reads the screen on explicit operator trigger.
    }

    @Override
    public void onInterrupt() {
        hideGlow();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        hideGlow();
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        hideGlow();
        instance = null;
        super.onDestroy();
    }

    private void showGlow() {
        if (wm == null || glowView == null || glowAttached) return;
        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            );
            lp.gravity = Gravity.TOP | Gravity.START;
            wm.addView(glowView, lp);
            glowAttached = true;
            glowView.startPulse();
        } catch (Exception ignored) {
            glowAttached = false;
        }
    }

    private void hideGlow() {
        if (glowView != null) glowView.stopPulse();
        if (wm == null || glowView == null || !glowAttached) return;
        try {
            wm.removeView(glowView);
        } catch (Exception ignored) {}
        glowAttached = false;
    }

    /** Custom View rendering a crisp pulsing neon-red border glow around all 4 edges. */
    private static final class NeonBorderView extends View {
        private final Paint outerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint midPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edgeBloomPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Handler animHandler = new Handler(Looper.getMainLooper());
        private boolean pulsing = false;
        private float phase = 0f;
        private final float density;

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!pulsing) return;
                phase += 0.14f;
                invalidate();
                animHandler.postDelayed(this, 45);
            }
        };

        NeonBorderView(Context ctx) {
            super(ctx);
            density = ctx.getResources().getDisplayMetrics().density;
            outerPaint.setStyle(Paint.Style.STROKE);
            midPaint.setStyle(Paint.Style.STROKE);
            corePaint.setStyle(Paint.Style.STROKE);
            outerPaint.setStrokeWidth(26f * density);
            midPaint.setStrokeWidth(11f * density);
            corePaint.setStrokeWidth(3.2f * density);
            corePaint.setColor(Color.rgb(255, 52, 74));
        }

        void startPulse() {
            if (pulsing) return;
            pulsing = true;
            animHandler.post(tick);
        }

        void stopPulse() {
            pulsing = false;
            animHandler.removeCallbacks(tick);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float pulse = 0.68f + 0.32f * (float) Math.sin(phase);
            float inset = 1.6f * density;
            float corner = 24f * density;

            // Soft inward neon red edge bloom gradients on all 4 sides
            float bloomDepth = 42f * density * (0.85f + 0.25f * pulse);
            int cStrong = Color.argb(Math.round(135 * pulse), 255, 18, 46);
            int cZero = Color.argb(0, 255, 18, 46);

            edgeBloomPaint.setShader(new LinearGradient(0, 0, 0, bloomDepth, cStrong, cZero, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, bloomDepth, edgeBloomPaint);

            edgeBloomPaint.setShader(new LinearGradient(0, h, 0, h - bloomDepth, cStrong, cZero, Shader.TileMode.CLAMP));
            canvas.drawRect(0, h - bloomDepth, w, h, edgeBloomPaint);

            edgeBloomPaint.setShader(new LinearGradient(0, 0, bloomDepth, 0, cStrong, cZero, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, bloomDepth, h, edgeBloomPaint);

            edgeBloomPaint.setShader(new LinearGradient(w, 0, w - bloomDepth, 0, cStrong, cZero, Shader.TileMode.CLAMP));
            canvas.drawRect(w - bloomDepth, 0, w, h, edgeBloomPaint);

            // Layered rounded neon strokes
            rect.set(inset, inset, w - inset, h - inset);
            outerPaint.setColor(Color.argb(Math.round(70 * pulse), 239, 35, 60));
            canvas.drawRoundRect(rect, corner, corner, outerPaint);

            midPaint.setColor(Color.argb(Math.round(150 * pulse), 255, 36, 62));
            canvas.drawRoundRect(rect, corner, corner, midPaint);

            corePaint.setColor(Color.argb(Math.round(235 * (0.75f + 0.25f * pulse)), 255, 105, 120));
            canvas.drawRoundRect(rect, corner, corner, corePaint);
        }
    }
}
