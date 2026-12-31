package home.cardcopier;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.drawable.ColorDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A card that slides up from the bottom with a question and big buttons: the app's dialogs. */
final class Sheet {
    enum Style { FILLED, TONAL, PLAIN }

    private final Activity activity;
    private final Dialog dialog;
    private final LinearLayout box;
    /** Everything above the buttons. It scrolls when it doesn't fit, so the buttons can always be reached. */
    private final LinearLayout words;
    private final LinearLayout buttons;
    private final int accent;
    private Runnable onCancel;
    private boolean closing;

    Sheet(Activity a, int accent, Stage.Badge icon, String title, String message) {
        this.activity = a;
        this.accent = accent;
        dialog = new Dialog(a);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        FrameLayout root = new FrameLayout(a);
        box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.shape(Ui.SURFACE, Ui.dp(a, 28), Ui.STROKE, Ui.dpi(a, 1)));
        int p = Ui.dpi(a, 22);
        box.setPadding(p, Ui.dpi(a, 22), p, Ui.dpi(a, 16));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        int m = Ui.dpi(a, 12);
        blp.setMargins(m, m, m, m);
        root.addView(box, blp);

        words = new LinearLayout(a);
        words.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(a);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalFadingEdgeEnabled(true); // so it shows when there's more
        scroll.setFadingEdgeLength(Ui.dpi(a, 28));
        scroll.addView(words);
        // With a weight, this is what gives way when the sheet would be taller than the screen.
        box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (icon != Stage.Badge.NONE) {
            words.addView(new BadgeIcon(a, icon, accent), new LinearLayout.LayoutParams(Ui.dpi(a, 48), Ui.dpi(a, 48)));
        }
        TextView t = new TextView(a);
        t.setText(title);
        t.setTextColor(Ui.TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        t.setTypeface(Ui.bold());
        t.setLineSpacing(0, 1.05f);
        LinearLayout.LayoutParams tlp = lp(a, 14);
        words.addView(t, tlp);
        if (message != null && !message.isEmpty()) {
            words.addView(line(message, 16, Ui.TEXT_2), lp(a, 8));
        }
        buttons = new LinearLayout(a);
        buttons.setOrientation(LinearLayout.VERTICAL);
        box.addView(buttons, lp(a, 18));

        dialog.setContentView(root);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnCancelListener(d -> {
            if (onCancel != null) {
                onCancel.run();
            }
        });
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.6f);
            w.setWindowAnimations(0); // the box animates itself
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    private static LinearLayout.LayoutParams lp(Context c, int topDp) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        l.topMargin = Ui.dpi(c, topDp);
        return l;
    }

    private TextView line(String text, float sp, int color) {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setLineSpacing(0, 1.18f);
        return t;
    }

    /** Numbered steps under the message. */
    Sheet steps(String... steps) {
        for (int i = 0; i < steps.length; i++) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView number = line(String.valueOf(i + 1), 14, accent);
            number.setTypeface(Ui.bold());
            number.setGravity(Gravity.CENTER);
            number.setIncludeFontPadding(false);
            number.setMinWidth(Ui.dpi(activity, 26));
            number.setMinHeight(Ui.dpi(activity, 26));
            number.setBackground(Ui.shape(Ui.alpha(accent, 0.16f), Ui.dp(activity, 13), 0, 0));
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.rightMargin = Ui.dpi(activity, 12);
            row.addView(number, nlp);
            row.addView(line(steps[i], 16, Ui.TEXT), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            words.addView(row, lp(activity, i == 0 ? 16 : 12));
        }
        return this;
    }

    /** A quieter line at the end. */
    Sheet note(String text) {
        words.addView(line(text, 14, Ui.TEXT_3), lp(activity, 12));
        return this;
    }

    Sheet input(EditText e) {
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.TEXT_3);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        e.setBackground(Ui.shape(Ui.SURFACE_HI, Ui.dp(activity, 16), Ui.STROKE, Ui.dpi(activity, 1)));
        int p = Ui.dpi(activity, 16);
        e.setPadding(p, p, p, p);
        words.addView(e, lp(activity, 16));
        return this;
    }

    Sheet button(String label, Style style, Runnable action) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        b.setTypeface(Ui.medium());
        b.setMinHeight(Ui.dpi(activity, 54));
        switch (style) {
            case FILLED:
                b.setTextColor(Ui.BG);
                b.setBackground(Ui.pill(activity, accent, 0, 0x33000000));
                break;
            case TONAL:
                b.setTextColor(Ui.TEXT);
                b.setBackground(Ui.pill(activity, Ui.SURFACE_HI, Ui.STROKE, 0x22FFFFFF));
                break;
            default:
                b.setTextColor(Ui.TEXT_2);
                b.setBackground(Ui.pill(activity, Color.TRANSPARENT, 0, 0x22FFFFFF));
                break;
        }
        Ui.pressable(b);
        b.setOnClickListener(v -> close(action));
        LinearLayout.LayoutParams l = lp(activity, buttons.getChildCount() == 0 ? 0 : 8);
        buttons.addView(b, l);
        return this;
    }

    /** Runs when the sheet is dismissed without a button (back, or a tap outside). */
    Sheet onCancel(Runnable r) {
        onCancel = r;
        return this;
    }

    boolean isOpen() {
        return dialog.isShowing() && !closing;
    }

    void show() {
        dialog.show();
        if (!Ui.animationsOn()) {
            return;
        }
        box.setAlpha(0f);
        box.setTranslationY(Ui.dp(activity, 90));
        box.animate().alpha(1f).translationY(0f).setDuration(380).setInterpolator(Ui.EASE_OUT).start();
    }

    /** Closes at once, running nothing (the app is being left). */
    void dismissQuietly() {
        closing = true;
        onCancel = null;
        try {
            dialog.dismiss(); // dismiss, unlike cancel, doesn't run the cancel listener
        } catch (RuntimeException ignored) {
            // activity already gone
        }
    }

    private void close(Runnable then) {
        if (closing) {
            return;
        }
        closing = true;
        Runnable finish = () -> {
            try {
                dialog.dismiss();
            } catch (RuntimeException ignored) {
                // activity already gone
            }
            if (then != null) {
                then.run();
            }
        };
        if (!Ui.animationsOn()) {
            finish.run();
            return;
        }
        box.animate().alpha(0f).translationY(Ui.dp(activity, 60)).setDuration(170).setInterpolator(Ui.EASE)
                .withEndAction(finish).start();
    }

    /** The round icon at the top of a sheet, and next to the news of a new version. */
    static final class BadgeIcon extends View {
        private final Stage.Badge badge;
        private final int color;
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Path seg = new Path();
        private final PathMeasure measure = new PathMeasure();

        BadgeIcon(Context c, Stage.Badge badge, int color) {
            super(c);
            this.badge = badge;
            this.color = color;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Ui.bold());
        }

        @Override
        protected void onDraw(Canvas c) {
            float r = Math.min(getWidth(), getHeight()) / 2f;
            Stage.drawBadge(c, badge, r, r, r, color, 1f, ink, stroke, text, path, seg, measure);
        }
    }
}
