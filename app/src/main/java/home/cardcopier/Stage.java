package home.cardcopier;

import android.animation.ArgbEvaluator;
import android.animation.TimeAnimator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.animation.OvershootInterpolator;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * The animated picture at the top of the screen: which card to tap next, and how the last tap went.
 * Everything is drawn in code. Continuous motion (rings, float, spinner) runs off one {@link TimeAnimator};
 * changes of state use short one-off animations.
 */
final class Stage extends View {

    enum Badge { NONE, CHECK, SHIELD, CROSS, BANG, QUESTION, INFO, DOWN }

    enum Scene {
        /** Waiting for the source card. */
        SOURCE(Ui.BLUE, Badge.NONE),
        /** Waiting for the destination card. */
        DESTINATION(Ui.TEAL, Badge.NONE),
        /** A card is being read or written; keeps the current colour. */
        WORKING(0, Badge.NONE),
        /** Copied: check mark and confetti. */
        COPIED(Ui.GREEN, Badge.CHECK),
        GOOD(Ui.GREEN, Badge.CHECK),
        /** Not written: the card is protected or could be a Yoto card. */
        REFUSED(Ui.RED, Badge.SHIELD),
        /** This card can't be used. */
        CANT_USE(Ui.RED, Badge.CROSS),
        PROBLEM(Ui.AMBER, Badge.BANG),
        ASK(Ui.AMBER, Badge.QUESTION),
        NOTE(Ui.AMBER, Badge.INFO),
        /** Check mode, waiting for a card. */
        CHECK(Ui.LILAC, Badge.NONE),
        CHECKED(Ui.LILAC, Badge.INFO),
        /** Check mode: a card Card Copier will never write to. */
        SAFE(Ui.BLUE, Badge.SHIELD),
        NO_NFC(Ui.SLATE, Badge.CROSS),
        NFC_OFF(Ui.AMBER, Badge.BANG);

        final int accent;
        final Badge badge;

        Scene(int accent, Badge badge) {
            this.accent = accent;
            this.badge = badge;
        }

        boolean waiting() {
            return this == SOURCE || this == DESTINATION || this == CHECK;
        }
    }

    private interface Setter {
        void set(float v);
    }

    private static final class Particle {
        float x;
        float y;
        float vx;
        float vy;
        float size;
        float life;
        float age;
        float rot;
        float spin;
        int color;
    }

    private final float u; // 1dp in pixels

    private Scene scene = Scene.SOURCE;
    private int accent = Ui.BLUE;
    private boolean pair;
    private String letter = "";
    private Badge shownBadge = Badge.NONE;

    // animated values
    private float pairF;
    private float waitF = 1f;
    private float workF;
    private float lensF;
    private float badgeF;
    private float tickF;
    private float shakeF = 1f;
    private float shakeAmp;
    private float time;

    private ValueAnimator accentAnim;
    private ValueAnimator pairAnim;
    private ValueAnimator waitAnim;
    private ValueAnimator workAnim;
    private ValueAnimator lensAnim;
    private ValueAnimator badgeAnim;
    private ValueAnimator tickAnim;
    private ValueAnimator shakeAnim;
    private TimeAnimator ticker;
    private final List<Particle> confetti = new ArrayList<>();
    private final Random random = new Random();

    // drawing
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    private final Path seg = new Path();
    private final PathMeasure measure = new PathMeasure();
    private int shaderAccent;
    private RadialGradient glowShader;
    private LinearGradient cardShader;
    private LinearGradient sourceShader;

    Stage(Context c) {
        super(c);
        u = Ui.dp(c, 1);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Ui.bold());
        shadow.setColor(0x66000000);
        setContentDescription("Card picture");
    }

    // ================================================================== public

    Scene scene() {
        return scene;
    }

    /** Shows (or hides) the source card on the left, with the first letter of its playlist. */
    void setPair(boolean on, String letter) {
        if (letter != null) {
            this.letter = letter;
        }
        if (on == pair) {
            invalidate();
            return;
        }
        pair = on;
        cancel(pairAnim);
        pairAnim = run(pairF, on ? 1f : 0f, 620, Ui.EASE, v -> pairF = v);
    }

    void setScene(Scene s) {
        scene = s;
        if (s != Scene.WORKING) {
            animateAccent(s.accent);
        }
        cancel(waitAnim);
        waitAnim = run(waitF, s.waiting() ? 1f : 0f, s.waiting() ? 420 : 200, Ui.EASE, v -> waitF = v);
        cancel(workAnim);
        workAnim = run(workF, s == Scene.WORKING ? 1f : 0f, s == Scene.WORKING ? 140 : 240, Ui.EASE, v -> workF = v);
        cancel(lensAnim);
        lensAnim = run(lensF, s == Scene.CHECK ? 1f : 0f, 360, Ui.EASE, v -> lensF = v);
        setBadge(s.badge);
        if (s == Scene.REFUSED || s == Scene.CANT_USE) {
            shake(11);
        } else if (s == Scene.PROBLEM) {
            shake(7);
        }
        if (s == Scene.COPIED) {
            burst();
        }
    }

    // ================================================================== animation plumbing

    private ValueAnimator run(float from, float to, long ms, TimeInterpolator in, Setter set) {
        ValueAnimator a = ValueAnimator.ofFloat(from, to);
        a.setDuration(ms);
        a.setInterpolator(in);
        a.addUpdateListener(an -> {
            set.set((float) an.getAnimatedValue());
            invalidate();
        });
        a.start();
        return a;
    }

    private static void cancel(ValueAnimator a) {
        if (a != null) {
            a.cancel();
        }
    }

    private void animateAccent(int target) {
        cancel(accentAnim);
        if (accent == target) {
            return;
        }
        accentAnim = ValueAnimator.ofObject(new ArgbEvaluator(), accent, target);
        accentAnim.setDuration(420);
        accentAnim.setInterpolator(Ui.EASE);
        accentAnim.addUpdateListener(a -> {
            accent = (int) a.getAnimatedValue();
            invalidate();
        });
        accentAnim.start();
    }

    private void setBadge(Badge b) {
        cancel(badgeAnim);
        cancel(tickAnim);
        if (b == Badge.NONE) {
            badgeAnim = run(badgeF, 0f, 180, Ui.EASE, v -> badgeF = v);
            return;
        }
        shownBadge = b;
        badgeF = 0f; // pop again even if it's the same badge: every tap gets visible feedback
        badgeAnim = run(0f, 1f, 520, new OvershootInterpolator(2.6f), v -> badgeF = v);
        if (b == Badge.CHECK) {
            tickF = 0f;
            tickAnim = ValueAnimator.ofFloat(0f, 1f);
            tickAnim.setStartDelay(150);
            tickAnim.setDuration(360);
            tickAnim.setInterpolator(Ui.EASE);
            tickAnim.addUpdateListener(a -> {
                tickF = (float) a.getAnimatedValue();
                invalidate();
            });
            tickAnim.start();
        }
    }

    private void shake(float ampDp) {
        shakeAmp = ampDp * u;
        cancel(shakeAnim);
        shakeAnim = run(0f, 1f, 560, new LinearInterpolator(), v -> shakeF = v);
    }

    private float shakeOffset() {
        if (shakeF >= 1f) {
            return 0f;
        }
        float k = 1f - shakeF;
        return (float) (Math.sin(shakeF * Math.PI * 8) * k * k * shakeAmp);
    }

    private void burst() {
        if (!Ui.animationsOn() || getWidth() == 0) {
            return;
        }
        float cx = activeX();
        float cy = cardCenterY();
        int[] colors = {Ui.GREEN, Ui.TEAL, Ui.BLUE, Ui.AMBER, Ui.LILAC, 0xFFFFFFFF};
        for (int i = 0; i < 28; i++) {
            Particle p = new Particle();
            double ang = -Math.PI / 2 + (random.nextDouble() - 0.5) * Math.PI * 1.7;
            float speed = (190 + random.nextFloat() * 250) * u;
            p.x = cx;
            p.y = cy;
            p.vx = (float) Math.cos(ang) * speed;
            p.vy = (float) Math.sin(ang) * speed;
            p.size = (3f + random.nextFloat() * 3f) * u;
            p.life = 0.9f + random.nextFloat() * 0.7f;
            p.rot = random.nextFloat() * 360f;
            p.spin = (random.nextFloat() - 0.5f) * 900f;
            p.color = colors[random.nextInt(colors.length)];
            confetti.add(p);
        }
    }

    private void stepParticles(float dt) {
        if (confetti.isEmpty()) {
            return;
        }
        float gravity = 620 * u;
        Iterator<Particle> it = confetti.iterator();
        while (it.hasNext()) {
            Particle p = it.next();
            p.age += dt;
            if (p.age >= p.life) {
                it.remove();
                continue;
            }
            p.vy += gravity * dt;
            p.vx *= (1f - 1.2f * dt);
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.rot += p.spin * dt;
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            startTicker();
        } else {
            stopTicker();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startTicker();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopTicker();
        super.onDetachedFromWindow();
    }

    private void startTicker() {
        if (ticker != null || !Ui.animationsOn()) {
            return;
        }
        final float start = time;
        ticker = new TimeAnimator();
        ticker.setTimeListener((anim, total, delta) -> {
            time = start + total / 1000f;
            stepParticles(Math.min(delta, 50) / 1000f);
            invalidate();
        });
        ticker.start();
    }

    private void stopTicker() {
        if (ticker != null) {
            ticker.cancel();
            ticker = null;
        }
    }

    /** For screen previews: jump the clock to a moment, so continuous motion is drawn as it would be then. */
    void setTimeForPreview(float seconds) {
        time = seconds;
        invalidate();
    }

    // ================================================================== layout

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(w, Math.round(250 * u));
    }

    private float cardW() {
        return 92 * u;
    }

    private float cardH() {
        return 134 * u;
    }

    private float cardCenterY() {
        return getHeight() / 2f - 4 * u;
    }

    private float floatY() {
        return (float) Math.sin(time * Math.PI * 2 / 3.4) * 4 * u * waitF;
    }

    /** Centre x of the card that's tapped next (the destination when the source card is shown). */
    private float activeX() {
        return getWidth() / 2f + pairF * 66 * u;
    }

    private float sourceX() {
        return getWidth() / 2f - pairF * 84 * u;
    }

    // ================================================================== drawing

    @Override
    protected void onDraw(Canvas c) {
        if (shaderAccent != accent || glowShader == null) {
            shaderAccent = accent;
            glowShader = new RadialGradient(0, 0, 170 * u, new int[]{Ui.alpha(accent, 0.24f), Ui.alpha(accent, 0.08f),
                    Ui.alpha(accent, 0f)}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            cardShader = new LinearGradient(0, -cardH() / 2, 0, cardH() / 2, Ui.alpha(accent, 0.34f),
                    Ui.alpha(accent, 0.07f), Shader.TileMode.CLAMP);
        }
        if (sourceShader == null) {
            sourceShader = new LinearGradient(0, -cardH() / 2, 0, cardH() / 2, Ui.alpha(Ui.BLUE, 0.85f),
                    Ui.alpha(0xFF3557C9, 0.85f), Shader.TileMode.CLAMP);
        }
        float ax = activeX() + shakeOffset();
        float cy = cardCenterY();
        float fy = floatY();

        // Soft light behind the active card: an ellipse that fades out before the top and bottom edges, so it's
        // never cut off in a hard line.
        c.save();
        c.translate(ax, cy);
        float ry = Math.max(1f, Math.min(cy, getHeight() - cy) - 3 * u);
        c.scale(1f, Math.min(1f, ry / (170 * u)));
        glow.setShader(glowShader);
        c.drawCircle(0, 0, 170 * u, glow);
        c.restore();

        drawRings(c, ax, cy + fy);
        drawFloorShadow(c, ax, cy, fy);
        if (pairF > 0.001f) {
            drawSourceCard(c, sourceX(), cy + fy * 0.6f);
            drawFlow(c, cy);
        }
        drawActiveCard(c, ax, cy + fy);
        drawSpinner(c, ax, cy + fy);
        drawLens(c, ax, cy + fy);
        drawBadgeOnStage(c, ax, cy + fy);
        drawConfetti(c);
    }

    private void drawRings(Canvas c, float x, float y) {
        float strength = waitF * (1f - workF);
        if (strength <= 0.01f) {
            return;
        }
        stroke.setShader(null);
        stroke.setPathEffect(null);
        stroke.setStrokeWidth(2f * u);
        for (int i = 0; i < 3; i++) {
            float p = (time / 2.1f + i / 3f) % 1f;
            float grow = p * 54 * u;
            float a = (float) Math.pow(1f - p, 1.7) * 0.55f * strength;
            stroke.setColor(Ui.alpha(accent, a));
            rect.set(x - cardW() / 2 - grow, y - cardH() / 2 - grow, x + cardW() / 2 + grow, y + cardH() / 2 + grow);
            float r = 14 * u + grow * 0.9f;
            c.drawRoundRect(rect, r, r, stroke);
        }
    }

    private void drawFloorShadow(Canvas c, float x, float cy, float fy) {
        float lift = fy / (4 * u); // -1..1
        shadow.setAlpha(Math.round(60 - lift * 14));
        float w = cardW() * (0.42f + lift * 0.03f);
        rect.set(x - w, cy + cardH() / 2 + 14 * u, x + w, cy + cardH() / 2 + 22 * u);
        c.drawOval(rect, shadow);
    }

    private void drawSourceCard(Canvas c, float x, float y) {
        float s = 0.72f;
        int a = Math.round(255 * Math.min(1f, pairF * 1.4f));
        c.save();
        c.translate(x, y);
        c.scale(s, s);
        c.rotate(-6f * pairF);
        rect.set(-cardW() / 2, -cardH() / 2, cardW() / 2, cardH() / 2);
        fill.setShader(sourceShader);
        fill.setAlpha(a);
        c.drawRoundRect(rect, 14 * u, 14 * u, fill);
        fill.setShader(null);
        stroke.setShader(null);
        stroke.setPathEffect(null);
        stroke.setStrokeWidth(2f * u);
        stroke.setColor(Ui.alpha(0xFFB9CCFF, 0.9f * a / 255f));
        c.drawRoundRect(rect, 14 * u, 14 * u, stroke);
        // The playlist's first letter, and a small lock: it's protected.
        text.setColor(Ui.alpha(0xFFFFFFFF, 0.95f * a / 255f));
        text.setTextSize(52 * u);
        Paint.FontMetrics fm = text.getFontMetrics();
        c.drawText(letter, 0, -6 * u - (fm.ascent + fm.descent) / 2, text);
        drawLock(c, 0, cardH() / 2 - 24 * u, 9 * u, Ui.alpha(0xFFFFFFFF, 0.85f * a / 255f));
        c.restore();
    }

    private void drawLock(Canvas c, float x, float y, float r, int color) {
        stroke.setColor(color);
        stroke.setStrokeWidth(r * 0.32f);
        rect.set(x - r * 0.55f, y - r * 1.35f, x + r * 0.55f, y - r * 0.15f);
        c.drawArc(rect, 180, 180, false, stroke);
        c.drawLine(x - r * 0.55f, y - r * 0.75f, x - r * 0.55f, y - r * 0.3f, stroke);
        c.drawLine(x + r * 0.55f, y - r * 0.75f, x + r * 0.55f, y - r * 0.3f, stroke);
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(color);
        rect.set(x - r * 0.85f, y - r * 0.4f, x + r * 0.85f, y + r * 0.75f);
        c.drawRoundRect(rect, r * 0.25f, r * 0.25f, ink);
    }

    /** Dots travelling from the source card to the destination card. */
    private void drawFlow(Canvas c, float cy) {
        float strength = waitF * Math.max(0f, pairF * 2f - 1f) * (1f - workF);
        if (strength <= 0.01f) {
            return;
        }
        float x0 = sourceX() + cardW() * 0.36f + 6 * u;
        float x1 = activeX() - cardW() / 2 - 10 * u;
        if (x1 <= x0) {
            return;
        }
        ink.setStyle(Paint.Style.FILL);
        for (int k = 0; k < 4; k++) {
            float p = (time * 0.75f + k / 4f) % 1f;
            float a = (float) Math.sin(p * Math.PI) * strength;
            ink.setColor(Ui.alpha(accent, a));
            c.drawCircle(x0 + (x1 - x0) * p, cy, (2f + 1.2f * (float) Math.sin(p * Math.PI)) * u, ink);
        }
    }

    private void drawActiveCard(Canvas c, float x, float y) {
        c.save();
        c.translate(x, y);
        rect.set(-cardW() / 2, -cardH() / 2, cardW() / 2, cardH() / 2);
        fill.setShader(cardShader);
        fill.setAlpha(255);
        c.drawRoundRect(rect, 14 * u, 14 * u, fill);
        fill.setShader(null);
        stroke.setShader(null);
        stroke.setStrokeWidth(2.2f * u);
        stroke.setColor(Ui.alpha(accent, 0.95f));
        // A blank destination is drawn dashed, with the dashes marching slowly.
        boolean blank = pair && (scene == Scene.DESTINATION || scene == Scene.WORKING);
        stroke.setPathEffect(blank ? new DashPathEffect(new float[]{9 * u, 7 * u}, -time * 22 * u) : null);
        c.drawRoundRect(rect, 14 * u, 14 * u, stroke);
        stroke.setPathEffect(null);

        // "Tap here" waves, fading out when a badge appears.
        float waves = (1f - Math.min(1f, badgeF)) * (1f - lensF * 0.7f);
        if (waves > 0.01f) {
            float pulse = 0.75f + 0.25f * (float) Math.sin(time * Math.PI * 2 / 1.6);
            stroke.setStrokeWidth(3.2f * u);
            float ox = -9 * u;
            for (int i = 0; i < 3; i++) {
                float r = (10 + i * 8) * u;
                float a = waves * (0.95f - i * 0.18f) * (i == 2 ? pulse : 1f);
                stroke.setColor(Ui.alpha(accent, a));
                rect.set(ox - r, -r, ox + r, r);
                c.drawArc(rect, -48, 96, false, stroke);
            }
            ink.setStyle(Paint.Style.FILL);
            ink.setColor(Ui.alpha(accent, waves));
            c.drawCircle(ox, 0, 3.2f * u, ink);
        }
        c.restore();
    }

    private void drawSpinner(Canvas c, float x, float y) {
        if (workF <= 0.01f) {
            return;
        }
        float g = 12 * u;
        rect.set(x - cardW() / 2 - g, y - cardH() / 2 - g, x + cardW() / 2 + g, y + cardH() / 2 + g);
        stroke.setPathEffect(null);
        stroke.setStrokeWidth(3.5f * u);
        stroke.setColor(Ui.alpha(accent, 0.25f * workF));
        float r = 14 * u + g;
        c.drawRoundRect(rect, r, r, stroke);
        // A bright comet running round the card.
        path.reset();
        path.addRoundRect(rect, r, r, Path.Direction.CW);
        measure.setPath(path, true);
        float len = measure.getLength();
        float head = (time * 1.25f % 1f) * len;
        float tail = len * 0.22f;
        stroke.setColor(Ui.alpha(accent, workF));
        seg.reset();
        if (head >= tail) {
            measure.getSegment(head - tail, head, seg, true);
        } else {
            measure.getSegment(len - (tail - head), len, seg, true);
            measure.getSegment(0, head, seg, true);
        }
        c.drawPath(seg, stroke);
    }

    private void drawLens(Canvas c, float x, float y) {
        if (lensF <= 0.01f) {
            return;
        }
        double ang = time * 1.7;
        float lx = x + (float) Math.cos(ang) * 16 * u;
        float ly = y + (float) Math.sin(ang) * 22 * u;
        float r = 15 * u;
        stroke.setPathEffect(null);
        stroke.setStrokeWidth(3.6f * u);
        stroke.setColor(Ui.alpha(0xFFFFFFFF, 0.92f * lensF));
        c.drawCircle(lx, ly, r, stroke);
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(Ui.alpha(0xFFFFFFFF, 0.12f * lensF));
        c.drawCircle(lx, ly, r - 2 * u, ink);
        stroke.setStrokeWidth(5f * u);
        c.drawLine(lx + r * 0.72f, ly + r * 0.72f, lx + r * 1.45f, ly + r * 1.45f, stroke);
    }

    private void drawBadgeOnStage(Canvas c, float x, float y) {
        if (badgeF <= 0.01f || shownBadge == Badge.NONE) {
            return;
        }
        float s = badgeF;
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(Ui.alpha(accent, 0.22f * Math.min(1f, s)));
        c.drawCircle(x, y, 46 * u * s, ink);
        drawBadge(c, shownBadge, x, y, 28 * u * s, accent, tickF, ink, stroke, text, path, seg, measure);
    }

    /** A filled circle with a white symbol in it. Also used by the sheet's icon. */
    static void drawBadge(Canvas c, Badge b, float x, float y, float r, int color, float tick, Paint ink, Paint stroke,
                          Paint text, Path path, Path seg, PathMeasure measure) {
        if (r <= 0.5f) {
            return;
        }
        ink.setStyle(Paint.Style.FILL);
        ink.setShader(null);
        ink.setColor(color);
        c.drawCircle(x, y, r, ink);
        int white = 0xFFFFFFFF;
        stroke.setShader(null);
        stroke.setPathEffect(null);
        stroke.setStrokeWidth(r * 0.17f);
        stroke.setColor(white);
        ink.setColor(white);
        switch (b) {
            case CHECK: {
                path.reset();
                path.moveTo(x - r * 0.42f, y + r * 0.02f);
                path.lineTo(x - r * 0.12f, y + r * 0.32f);
                path.lineTo(x + r * 0.44f, y - r * 0.3f);
                measure.setPath(path, false);
                seg.reset();
                measure.getSegment(0, measure.getLength() * Math.max(0f, Math.min(1f, tick)), seg, true);
                c.drawPath(seg, stroke);
                break;
            }
            case SHIELD:
                c.drawPath(Ui.shieldPath(x, y - r * 0.04f, r * 0.56f), ink);
                break;
            case CROSS:
                c.drawLine(x - r * 0.3f, y - r * 0.3f, x + r * 0.3f, y + r * 0.3f, stroke);
                c.drawLine(x + r * 0.3f, y - r * 0.3f, x - r * 0.3f, y + r * 0.3f, stroke);
                break;
            case BANG:
                c.drawLine(x, y - r * 0.42f, x, y + r * 0.1f, stroke);
                c.drawCircle(x, y + r * 0.4f, r * 0.1f, ink);
                break;
            case INFO:
                c.drawCircle(x, y - r * 0.4f, r * 0.1f, ink);
                c.drawLine(x, y - r * 0.1f, x, y + r * 0.42f, stroke);
                break;
            case DOWN: // a new version: an arrow into a tray
                c.drawLine(x, y - r * 0.46f, x, y + r * 0.14f, stroke);
                c.drawLine(x - r * 0.25f, y - r * 0.1f, x, y + r * 0.15f, stroke);
                c.drawLine(x + r * 0.25f, y - r * 0.1f, x, y + r * 0.15f, stroke);
                c.drawLine(x - r * 0.36f, y + r * 0.46f, x + r * 0.36f, y + r * 0.46f, stroke);
                break;
            case QUESTION: {
                text.setColor(white);
                text.setTextSize(r * 1.25f);
                Paint.FontMetrics fm = text.getFontMetrics();
                c.drawText("?", x, y - (fm.ascent + fm.descent) / 2, text);
                break;
            }
            default:
                break;
        }
    }

    private void drawConfetti(Canvas c) {
        if (confetti.isEmpty()) {
            return;
        }
        ink.setStyle(Paint.Style.FILL);
        for (Particle p : confetti) {
            float k = p.age / p.life;
            float a = k < 0.6f ? 1f : 1f - (k - 0.6f) / 0.4f;
            ink.setColor(Ui.alpha(p.color, a));
            c.save();
            c.translate(p.x, p.y);
            c.rotate(p.rot);
            rect.set(-p.size, -p.size * 0.45f, p.size, p.size * 0.45f);
            c.drawRoundRect(rect, p.size * 0.3f, p.size * 0.3f, ink);
            c.restore();
        }
    }
}
