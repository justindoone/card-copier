package home.cardcopier;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * "1 Source · 2 Destination", with a highlight that slides to the current step; in check or wipe mode, the
 * highlight spans the bar and a label says which mode it is.
 */
final class StepBar extends View {
    private final float u;
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint num = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float pos;      // 0 = step 1, 1 = step 2
    private float modeF;    // 0 = steps, 1 = a mode label
    private String modeText = "";
    private int accent = Ui.BLUE;
    private ValueAnimator posAnim;
    private ValueAnimator modeAnim;
    private ValueAnimator accentAnim;

    StepBar(Context c) {
        super(c);
        u = Ui.dp(c, 1);
        label.setTextAlign(Paint.Align.LEFT);
        label.setTypeface(Ui.medium());
        label.setTextSize(14.5f * u);
        num.setTextAlign(Paint.Align.CENTER);
        num.setTypeface(Ui.bold());
        num.setTextSize(12f * u);
    }

    /** {@code modeLabel}: shown instead of the steps (check or wipe mode), or null for the steps. */
    void setState(int step, String modeLabel, int accentColor) {
        float p = step <= 1 ? 0f : 1f;
        if (posAnim != null) {
            posAnim.cancel();
        }
        posAnim = animate(pos, p, v -> pos = v);
        if (modeAnim != null) {
            modeAnim.cancel();
        }
        if (modeLabel != null) {
            modeText = modeLabel;
        }
        modeAnim = animate(modeF, modeLabel != null ? 1f : 0f, v -> modeF = v);
        if (accentColor != accent) {
            if (accentAnim != null) {
                accentAnim.cancel();
            }
            accentAnim = ValueAnimator.ofObject(new ArgbEvaluator(), accent, accentColor);
            accentAnim.setDuration(420);
            accentAnim.setInterpolator(Ui.EASE);
            accentAnim.addUpdateListener(a -> {
                accent = (int) a.getAnimatedValue();
                invalidate();
            });
            accentAnim.start();
        }
    }

    private interface Setter {
        void set(float v);
    }

    private ValueAnimator animate(float from, float to, Setter s) {
        ValueAnimator a = ValueAnimator.ofFloat(from, to);
        a.setDuration(480);
        a.setInterpolator(Ui.EASE);
        a.addUpdateListener(an -> {
            s.set((float) an.getAnimatedValue());
            invalidate();
        });
        a.start();
        return a;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), Math.round(48 * u));
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth();
        float h = getHeight();
        float r = h / 2;
        rect.set(0, 0, w, h);
        track.setStyle(Paint.Style.FILL);
        track.setColor(Ui.SURFACE_HI);
        c.drawRoundRect(rect, r, r, track);
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeWidth(u);
        track.setColor(Ui.STROKE);
        c.drawRoundRect(rect, r, r, track);

        // Highlight: half width on a step, full width in check or wipe mode.
        float pad = 4 * u;
        float half = (w - 2 * pad) / 2;
        float left = pad + pos * half;
        float right = left + half;
        left += (pad - left) * modeF;
        right += (w - pad - right) * modeF;
        rect.set(left, pad, right, h - pad);
        float hr = (h - 2 * pad) / 2;
        hi.setStyle(Paint.Style.FILL);
        hi.setColor(Ui.alpha(accent, 0.2f));
        c.drawRoundRect(rect, hr, hr, hi);
        hi.setStyle(Paint.Style.STROKE);
        hi.setStrokeWidth(u);
        hi.setColor(Ui.alpha(accent, 0.55f));
        c.drawRoundRect(rect, hr, hr, hi);

        float stepsAlpha = 1f - modeF;
        if (stepsAlpha > 0.01f) {
            drawStep(c, 0, "1", "Source", pad, half, h, stepsAlpha);
            drawStep(c, 1, "2", "Destination", pad + half, half, h, stepsAlpha);
        }
        if (modeF > 0.01f) {
            String t = modeText;
            label.setColor(Ui.alpha(Ui.TEXT, modeF));
            float tw = label.measureText(t);
            Paint.FontMetrics fm = label.getFontMetrics();
            c.drawText(t, (w - tw) / 2, h / 2 - (fm.ascent + fm.descent) / 2, label);
        }
    }

    private void drawStep(Canvas c, int i, String n, String name, float x0, float width, float h, float alpha) {
        float active = 1f - Math.min(1f, Math.abs(pos - i));
        float nr = 10 * u;
        float gap = 8 * u;
        float tw = label.measureText(name);
        float total = nr * 2 + gap + tw;
        float sx = x0 + (width - total) / 2;
        float cy = h / 2;
        hi.setStyle(Paint.Style.FILL);
        hi.setColor(Ui.alpha(Ui.mix(Ui.STROKE, accent, active), alpha));
        c.drawCircle(sx + nr, cy, nr, hi);
        num.setColor(Ui.alpha(Ui.mix(Ui.TEXT_2, Ui.BG, active), alpha));
        Paint.FontMetrics fm = num.getFontMetrics();
        c.drawText(n, sx + nr, cy - (fm.ascent + fm.descent) / 2, num);
        label.setColor(Ui.alpha(Ui.mix(Ui.TEXT_3, Ui.TEXT, active), alpha));
        Paint.FontMetrics lm = label.getFontMetrics();
        c.drawText(name, sx + nr * 2 + gap, cy - (lm.ascent + lm.descent) / 2, label);
    }
}
