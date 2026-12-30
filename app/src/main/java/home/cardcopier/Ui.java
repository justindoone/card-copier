package home.cardcopier;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.TextView;

/** Colours, shapes, glyphs and the small animations the screen shares. */
final class Ui {
    private Ui() {
    }

    // ------------------------------------------------------------------ palette (dark)

    static final int BG = 0xFF0A0E13;
    static final int SURFACE = 0xFF121921;
    static final int SURFACE_HI = 0xFF19222D;
    static final int STROKE = 0xFF243041;
    static final int TEXT = 0xFFF3F6FA;
    static final int TEXT_2 = 0xFFB3BFCC;
    static final int TEXT_3 = 0xFF7D8B9C;

    static final int BLUE = 0xFF5B8CFF;
    static final int TEAL = 0xFF2DD4BF;
    static final int GREEN = 0xFF34D399;
    static final int RED = 0xFFFF6B6B;
    static final int AMBER = 0xFFFBBF24;
    static final int LILAC = 0xFFA78BFA;
    static final int SLATE = 0xFF94A3B8;

    /** Material motion curves: things arriving decelerate hard; things moving use the standard curve. */
    static final PathInterpolator EASE_OUT = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
    static final PathInterpolator EASE = new PathInterpolator(0.2f, 0f, 0f, 1f);

    // ------------------------------------------------------------------ sizes and colours

    static float dp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    static int dpi(Context c, float v) {
        return Math.round(dp(c, v));
    }

    /** The colour with its alpha set to {@code a} (0-1). */
    static int alpha(int color, float a) {
        return (color & 0x00FFFFFF) | (Math.round(Math.max(0f, Math.min(1f, a)) * 255) << 24);
    }

    static int mix(int from, int to, float f) {
        float g = 1f - f;
        return Color.argb(Math.round(Color.alpha(from) * g + Color.alpha(to) * f),
                Math.round(Color.red(from) * g + Color.red(to) * f),
                Math.round(Color.green(from) * g + Color.green(to) * f),
                Math.round(Color.blue(from) * g + Color.blue(to) * f));
    }

    static Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    static Typeface bold() {
        return Typeface.create("sans-serif", Typeface.BOLD);
    }

    static boolean animationsOn() {
        return Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled();
    }

    // ------------------------------------------------------------------ shapes

    static GradientDrawable shape(int fill, float radius, int stroke, int strokeWidth) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(radius);
        if (strokeWidth > 0) {
            g.setStroke(strokeWidth, stroke);
        }
        return g;
    }

    /** A rounded panel. */
    static GradientDrawable panel(Context c) {
        return shape(SURFACE, dp(c, 22), STROKE, dpi(c, 1));
    }

    /** Pill-shaped button background with a ripple. {@code stroke} 0 means no outline. */
    static Drawable pill(Context c, int fill, int stroke, int ripple) {
        GradientDrawable body = shape(fill, dp(c, 100), stroke, stroke == 0 ? 0 : dpi(c, 1.5f));
        GradientDrawable mask = shape(Color.WHITE, dp(c, 100), 0, 0);
        return new RippleDrawable(ColorStateList.valueOf(ripple), body, mask);
    }

    /** Makes a view sink a little while it's pressed, and spring back. */
    static void pressable(View v) {
        StateListAnimator s = new StateListAnimator();
        s.addState(new int[]{android.R.attr.state_pressed}, scaleTo(0.96f, 90));
        s.addState(new int[]{}, scaleTo(1f, 180));
        v.setStateListAnimator(s);
    }

    private static AnimatorSet scaleTo(float s, long ms) {
        AnimatorSet set = new AnimatorSet();
        set.playTogether(ObjectAnimator.ofFloat(null, View.SCALE_X, s), ObjectAnimator.ofFloat(null, View.SCALE_Y, s));
        set.setDuration(ms);
        set.setInterpolator(EASE);
        return set;
    }

    // ------------------------------------------------------------------ motion

    /** Changes a text with a quick fade and lift instead of a jump. */
    static void swapText(TextView tv, CharSequence text) {
        String target = text == null ? "" : text.toString();
        Object current = tv.getTag();
        if (target.equals(current)) {
            return;
        }
        tv.setTag(target);
        if (!animationsOn() || !tv.isLaidOut() || tv.getText().length() == 0) {
            tv.animate().cancel();
            tv.setAlpha(1f);
            tv.setTranslationY(0f);
            tv.setText(text);
            return;
        }
        float lift = dp(tv.getContext(), 7);
        tv.animate().cancel();
        tv.animate().alpha(0f).translationY(-lift).setDuration(110).setInterpolator(EASE).withEndAction(() -> {
            tv.setText(text);
            tv.setTranslationY(lift);
            tv.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(EASE_OUT).start();
        }).start();
    }

    /** Shows or hides a view with a fade, a small lift and a scale. */
    static void reveal(View v, boolean show) {
        boolean shown = v.getVisibility() == View.VISIBLE && v.getTag(R_TAG_HIDING) == null;
        if (show == shown) {
            return;
        }
        v.animate().cancel();
        if (!animationsOn()) {
            v.setVisibility(show ? View.VISIBLE : View.GONE);
            v.setAlpha(1f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setTranslationY(0f);
            v.setTag(R_TAG_HIDING, null);
            return;
        }
        if (show) {
            v.setTag(R_TAG_HIDING, null);
            v.setVisibility(View.VISIBLE);
            v.setAlpha(0f);
            v.setScaleX(0.94f);
            v.setScaleY(0.94f);
            v.setTranslationY(dp(v.getContext(), 6));
            v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(320).setInterpolator(EASE_OUT)
                    .start();
        } else {
            v.setTag(R_TAG_HIDING, Boolean.TRUE);
            v.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(160).setInterpolator(EASE).withEndAction(() -> {
                v.setVisibility(View.GONE);
                v.setTag(R_TAG_HIDING, null);
                v.setAlpha(1f);
                v.setScaleX(1f);
                v.setScaleY(1f);
            }).start();
        }
    }

    /** View tag key for {@link #reveal}: marks a view that is fading out. */
    private static final int R_TAG_HIDING = R.id.tag_hiding;

    static void haptic(View v, boolean good) {
        int kind;
        if (Build.VERSION.SDK_INT >= 30) {
            kind = good ? HapticFeedbackConstants.CONFIRM : HapticFeedbackConstants.REJECT;
        } else {
            kind = good ? HapticFeedbackConstants.VIRTUAL_KEY : HapticFeedbackConstants.LONG_PRESS;
        }
        v.performHapticFeedback(kind);
    }

    // ------------------------------------------------------------------ glyphs

    enum GlyphKind { LOCK, SHIELD, DOT, CHEVRON, CARDS }

    /** Small vector glyphs drawn in code (no image files). */
    static final class Glyph extends Drawable {
        private final GlyphKind kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int size;

        Glyph(Context c, GlyphKind kind, int color, float sizeDp) {
            this.kind = kind;
            this.size = dpi(c, sizeDp);
            paint.setColor(color);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setBounds(0, 0, size, size);
        }

        void setColor(int color) {
            paint.setColor(color);
            invalidateSelf();
        }

        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public void draw(Canvas c) {
            float w = getBounds().width();
            float x = getBounds().left;
            float y = getBounds().top;
            float s = w / 24f; // drawn on a 24-unit grid
            c.save();
            c.translate(x, y);
            c.scale(s, s);
            switch (kind) {
                case LOCK: {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2.4f);
                    c.drawArc(new RectF(7.5f, 3.5f, 16.5f, 13.5f), 180, 180, false, paint);
                    c.drawLine(7.5f, 8.5f, 7.5f, 11f, paint);
                    c.drawLine(16.5f, 8.5f, 16.5f, 11f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    c.drawRoundRect(new RectF(5f, 10.5f, 19f, 21f), 3f, 3f, paint);
                    break;
                }
                case SHIELD: {
                    paint.setStyle(Paint.Style.FILL);
                    c.drawPath(shieldPath(12, 12, 9.5f), paint);
                    break;
                }
                case DOT:
                    paint.setStyle(Paint.Style.FILL);
                    c.drawCircle(12, 12, 6, paint);
                    break;
                case CHEVRON: {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2.6f);
                    Path p = new Path();
                    p.moveTo(6, 9);
                    p.lineTo(12, 15);
                    p.lineTo(18, 9);
                    c.drawPath(p, paint);
                    break;
                }
                default: { // CARDS
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    c.drawRoundRect(new RectF(3f, 5f, 14f, 20f), 2.5f, 2.5f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    c.drawRoundRect(new RectF(10f, 3f, 21f, 18f), 2.5f, 2.5f, paint);
                    break;
                }
            }
            c.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            paint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** A shield centred on (cx, cy), {@code r} from the centre to the top corners. */
    static Path shieldPath(float cx, float cy, float r) {
        Path p = new Path();
        float top = cy - r;
        p.moveTo(cx, top);
        p.cubicTo(cx + r * 0.45f, top + r * 0.32f, cx + r * 0.8f, top + r * 0.3f, cx + r * 0.85f, top + r * 0.25f);
        p.cubicTo(cx + r * 0.9f, cy + r * 0.35f, cx + r * 0.55f, cy + r * 0.8f, cx, cy + r * 1.05f);
        p.cubicTo(cx - r * 0.55f, cy + r * 0.8f, cx - r * 0.9f, cy + r * 0.35f, cx - r * 0.85f, top + r * 0.25f);
        p.cubicTo(cx - r * 0.8f, top + r * 0.3f, cx - r * 0.45f, top + r * 0.32f, cx, top);
        p.close();
        return p;
    }
}
