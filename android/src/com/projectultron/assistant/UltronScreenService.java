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
