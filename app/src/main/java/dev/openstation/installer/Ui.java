package dev.openstation.installer;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * Programmatic design system for the installer screens: one dark palette, one type scale,
 * rounded surfaces, and a single accent. No XML resources — the whole UI is built in Java.
 */
final class Ui {
    private Ui() {
    }

    // Palette -------------------------------------------------------------------------------
    static final int BG_TOP = 0xFF0A0E13;
    static final int BG_BOTTOM = 0xFF0F1620;
    static final int SURFACE = 0xFF121922;
    static final int SURFACE_2 = 0xFF19222D;
    static final int STROKE = 0xFF243040;
    static final int TEXT = 0xFFE8EEF5;
    static final int MUTED = 0xFF94A3B4;
    static final int DIM = 0xFF5E6E80;
    static final int ACCENT = 0xFF5CE08B;
    static final int ACCENT_DEEP = 0xFF2FA968;
    static final int ACCENT_INK = 0xFF06130B;
    static final int DANGER = 0xFFF87168;
    static final int WARN = 0xFFF2C14E;

    private static final Typeface MEDIUM =
            Typeface.create("sans-serif-medium", Typeface.NORMAL);

    // Primitives ----------------------------------------------------------------------------

    static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }

    static GradientDrawable shape(int color, float radiusDp, Context context) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(context, radiusDp));
        return d;
    }

    static GradientDrawable shape(int color, float radiusDp, Context context,
                                  float strokeDp, int strokeColor) {
        GradientDrawable d = shape(color, radiusDp, context);
        d.setStroke(dp(context, strokeDp), strokeColor);
        return d;
    }

    private static Drawable pressed(Drawable content, float radiusDp, Context context) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(context, radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(0x2EFFFFFF), content, mask);
    }

    /** Root background: a calm vertical wash from near-black to a slightly bluer night. */
    static Drawable background(Context context) {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOTTOM});
    }

    static void scrimBars(Activity activity) {
        activity.getWindow().setStatusBarColor(BG_TOP);
        activity.getWindow().setNavigationBarColor(BG_BOTTOM);
    }

    // Cards ---------------------------------------------------------------------------------

    static LinearLayout card(Activity activity) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(shape(SURFACE, 18, activity, 1, STROKE));
        int p = dp(activity, 16);
        card.setPadding(p, p, p, p);
        return card;
    }

    static TextView section(Activity activity, String text) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextColor(DIM);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        view.setTypeface(MEDIUM);
        view.setLetterSpacing(0.14f);
        return view;
    }

    static TextView title(Activity activity, String text) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextColor(TEXT);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setIncludeFontPadding(false);
        return view;
    }

    static TextView subtitle(Activity activity, String text) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextColor(MUTED);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        view.setLineSpacing(dp(activity, 2), 1f);
        return view;
    }

    static TextView body(Activity activity, String text, float sizeSp, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setLineSpacing(dp(activity, 2), 1f);
        return view;
    }

    /** A small filled dot used as a status lamp. */
    static View dot(Activity activity, int color, int sizeDp) {
        View view = new View(activity);
        view.setBackground(shape(color, sizeDp / 2f, activity));
        return view;
    }

    static void recolor(View dot, int color) {
        Drawable background = dot.getBackground();
        if (background instanceof GradientDrawable) {
            ((GradientDrawable) background.mutate()).setColor(color);
        }
    }

    // Inputs --------------------------------------------------------------------------------

    static EditText field(Activity activity, String hint) {
        EditText edit = new EditText(activity);
        edit.setHint(hint);
        edit.setTextColor(TEXT);
        edit.setHintTextColor(DIM);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        edit.setTypeface(Typeface.MONOSPACE);
        edit.setSingleLine(true);
        edit.setBackground(shape(SURFACE_2, 12, activity, 1, STROKE));
        int ph = dp(activity, 12);
        int pv = dp(activity, 10);
        edit.setPadding(ph, pv, ph, pv);
        return edit;
    }

    // Buttons -------------------------------------------------------------------------------

    private static Button base(Activity activity, String text, int normal, int disabled) {
        Button button = new Button(activity);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        button.setTypeface(MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setStateListAnimator(null);
        button.setElevation(0);
        button.setTextColor(new ColorStateList(
                new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{disabled, normal}));
        int ph = dp(activity, 10);
        int pv = dp(activity, 13);
        button.setPadding(ph, pv, ph, pv);
        return button;
    }

    static Button primaryButton(Activity activity, String text) {
        Button button = base(activity, text, ACCENT_INK, 0xFF4A6A57);
        GradientDrawable fill = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{ACCENT_DEEP, ACCENT});
        fill.setCornerRadius(dp(activity, 14));
        button.setBackground(pressed(fill, 14, activity));
        return button;
    }

    static Button secondaryButton(Activity activity, String text) {
        Button button = base(activity, text, TEXT, DIM);
        button.setBackground(pressed(
                shape(SURFACE_2, 14, activity, 1, STROKE), 14, activity));
        return button;
    }

    static Button ghostButton(Activity activity, String text, int color) {
        Button button = base(activity, text, color, DIM);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(activity, 14));
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x22FFFFFF), null, mask));
        return button;
    }

    static Button dangerButton(Activity activity, String text) {
        Button button = base(activity, text, DANGER, DIM);
        button.setBackground(pressed(
                shape(0x14F87168, 14, activity, 1, 0x66F87168), 14, activity));
        return button;
    }

    // Progress ------------------------------------------------------------------------------

    static ProgressBar progress(Activity activity) {
        ProgressBar bar = new ProgressBar(activity, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        bar.setBackground(shape(0xFF1B2430, 4, activity, 1, STROKE));
        GradientDrawable fill = shape(ACCENT, 4, activity);
        bar.setProgressDrawable(new ClipDrawable(fill, Gravity.LEFT,
                ClipDrawable.HORIZONTAL));
        return bar;
    }

    // Layout helpers ------------------------------------------------------------------------

    static LinearLayout.LayoutParams lp(int width, int height) {
        return new LinearLayout.LayoutParams(width, height);
    }

    static LinearLayout.LayoutParams lp(int width, int height, float weight) {
        return new LinearLayout.LayoutParams(width, height, weight);
    }

    static LinearLayout.LayoutParams margins(LinearLayout.LayoutParams params,
                                             Context context, float left, float top,
                                             float right, float bottom) {
        params.setMargins(dp(context, left), dp(context, top), dp(context, right),
                dp(context, bottom));
        return params;
    }

    // Logo ----------------------------------------------------------------------------------

    /** A small "broadcast from the station" mark drawn with Canvas — no image assets. */
    static final class MarkView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arc = new RectF();
        private GradientDrawable tile;

        MarkView(Activity activity) {
            super(activity);
            fill.setColor(ACCENT);
            stroke.setColor(ACCENT);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(dp(activity, 1.8f));
            stroke.setStrokeCap(Paint.Cap.ROUND);
            tile = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{0x335CE08B, 0x0F5CE08B});
            tile.setStroke(dp(activity, 1), 0x665CE08B);
            tile.setCornerRadius(dp(activity, 13));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            tile.setBounds(0, 0, w, h);
            tile.draw(canvas);

            float cx = w / 2f;
            float cy = h * 0.66f;
            for (int ring = 1; ring <= 3; ring++) {
                float r = w * 0.115f * ring;
                arc.set(cx - r, cy - r, cx + r, cy + r);
                canvas.drawArc(arc, 206, 128, false, stroke);
            }
            canvas.drawCircle(cx, cy, w * 0.055f, fill);
        }
    }

    /**
     * Six-step pipeline strip: numbered nodes on a rail with a caption under each node.
     * State 0..6 = how many steps are complete; {@code failed} paints the current node red.
     */
    static final class StepperView extends View {
        private static final String[] LABELS = {
                "Хотспот", "DNS/Quasar", "BLE", "OTA 0921", "ADB", "Готово"
        };

        private final Paint rail = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint node = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint number = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Path check = new Path();

        private int step;
        private boolean failed;

        StepperView(Activity activity) {
            super(activity);
            rail.setStyle(Paint.Style.STROKE);
            rail.setStrokeWidth(dp(activity, 2));
            rail.setStrokeCap(Paint.Cap.ROUND);
            node.setStyle(Paint.Style.FILL);
            glyph.setStyle(Paint.Style.STROKE);
            glyph.setStrokeWidth(dp(activity, 2));
            glyph.setStrokeCap(Paint.Cap.ROUND);
            glyph.setStrokeJoin(Paint.Join.ROUND);
            // StaticLayout centers each line inside the layout box; a CENTER-aligned paint
            // would center it around x=0 instead and shift every caption off its node.
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9.5f,
                    activity.getResources().getDisplayMetrics()));
            text.setTypeface(MEDIUM);
            text.setTextAlign(Paint.Align.LEFT);
            number.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f,
                    activity.getResources().getDisplayMetrics()));
            number.setTypeface(MEDIUM);
            number.setTextAlign(Paint.Align.CENTER);
        }

        void setProgress(int step, boolean failed) {
            int clamped = Math.max(0, Math.min(LABELS.length, step));
            if (this.step == clamped && this.failed == failed) {
                return;
            }
            this.step = clamped;
            this.failed = failed;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            setMeasuredDimension(width, dp(getContext(), 62));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            float labelWidth = w / (float) LABELS.length - dp(getContext(), 4);
            float nodeY = dp(getContext(), 14);
            float radius = dp(getContext(), 10.5f);
            float slot = w / (float) LABELS.length;

            for (int i = 0; i < LABELS.length - 1; i++) {
                float x1 = slot * (i + 0.5f) + radius + dp(getContext(), 3);
                float x2 = slot * (i + 1.5f) - radius - dp(getContext(), 3);
                rail.setColor(i + 1 <= step ? ACCENT_DEEP : STROKE);
                canvas.drawLine(x1, nodeY, x2, nodeY, rail);
            }

            for (int i = 0; i < LABELS.length; i++) {
                float cx = slot * (i + 0.5f);
                boolean done = i < step;
                boolean current = i == step;
                boolean bad = current && failed;

                if (done) {
                    node.setStyle(Paint.Style.FILL);
                    node.setColor(ACCENT);
                    canvas.drawCircle(cx, nodeY, radius, node);
                    drawCheck(canvas, cx, nodeY, radius);
                } else {
                    node.setStyle(Paint.Style.FILL);
                    node.setColor(SURFACE_2);
                    canvas.drawCircle(cx, nodeY, radius, node);
                    node.setStyle(Paint.Style.STROKE);
                    node.setStrokeWidth(dp(getContext(), bad ? 2f : 1.5f));
                    node.setColor(bad ? DANGER : current ? ACCENT : STROKE);
                    canvas.drawCircle(cx, nodeY, radius, node);
                    number.setColor(bad ? DANGER : current ? ACCENT : DIM);
                    drawCentered(canvas, String.valueOf(i + 1), cx, nodeY, number);
                }

                text.setColor(done ? TEXT : bad ? DANGER : current ? ACCENT : DIM);
                StaticLayout layout = StaticLayout.Builder
                        .obtain(LABELS[i], 0, LABELS[i].length(), text,
                                Math.round(labelWidth))
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setMaxLines(2)
                        .build();
                canvas.save();
                canvas.translate(cx - labelWidth / 2f,
                        dp(getContext(), 28));
                layout.draw(canvas);
                canvas.restore();
            }
        }

        private void drawCheck(Canvas canvas, float cx, float cy, float radius) {
            glyph.setColor(ACCENT_INK);
            check.reset();
            check.moveTo(cx - radius * 0.36f, cy + radius * 0.02f);
            check.lineTo(cx - radius * 0.08f, cy + radius * 0.3f);
            check.lineTo(cx + radius * 0.38f, cy - radius * 0.28f);
            canvas.drawPath(check, glyph);
        }

        private void drawCentered(Canvas canvas, String value, float cx, float cy, Paint paint) {
            canvas.drawText(value, cx,
                    cy - (paint.ascent() + paint.descent()) / 2f, paint);
        }
    }
}
