package com.simpletvlauncher;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.TextView;

/**
 * Надпись приложения. С «Контрастными надписями» и на светлых обоях (UI.shade) под светлым текстом лежит едва заметная
 * дымка — короткое тёмное свечение во все стороны.
 */
final class OutlineText extends TextView {
    private final float s;
    private boolean haze, fine;
    private int base;           // цвет надписи без дымки

    OutlineText(Context c) {
        super(c);
        s = UI.scale(c);
        UI.crisp(getPaint());
        base = getCurrentTextColor();
        fine = UI.fineScreen(c);
    }

    private float fineRadius = UI.HAZE_FINE_RADIUS;

    static CharSequence centerDots(String text) {
        android.text.SpannableString result = new android.text.SpannableString(text);
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '·')
            result.setSpan(new CenterDot(), i, i + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return result;
    }

    private static final class CenterDot extends android.text.style.ReplacementSpan {
        private final android.graphics.Path path = new android.graphics.Path();
        private final android.graphics.RectF bounds = new android.graphics.RectF();

        private float middle(android.graphics.Paint p, String s) {
            p.getTextPath(s, 0, 1, 0, 0, path);
            path.computeBounds(bounds, true);
            return bounds.centerY();
        }

        @Override public int getSize(android.graphics.Paint p, CharSequence text, int start, int end,
                android.graphics.Paint.FontMetricsInt fm) {
            return Math.round(p.measureText("·"));
        }

        @Override public void draw(android.graphics.Canvas c, CharSequence text, int start, int end,
                float x, int top, int y, int bottom, android.graphics.Paint p) {
            c.drawText("·", x, y + middle(p, "х") - middle(p, "·"), p);
        }
    }

    /** Надпись на экране, где обои и так затемнены и размыты: тонкой дымке хватает совсем маленького размера. */
    void tinyHaze() {
        fine = true;
        fineRadius = UI.HAZE_TINY_RADIUS;
    }

    /** Мелкая разрежённая надпись: ей нужна тонкая дымка. */
    void fine() {
        fine = true;
    }

    @Override public void setTextColor(int color) {
        base = color;
        super.setTextColor(shown(color));
    }

    /** Под тонкой дымкой буквы плотнее. */
    private int shown(int color) {
        return haze && fine && UI.FINE_ALPHA != 0 && UI.light(color) ? ColorUtil.alpha(color, UI.FINE_ALPHA) : color;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // свечение выходит за границы самой надписи: родитель не должен его обрезать
        if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).setClipChildren(false);
    }

    @Override protected void onDraw(android.graphics.Canvas c) {
        boolean want = UI.light(getCurrentTextColor()) && (UI.contrast || UI.shade);
        if (want != haze) {
            haze = want;
            // через сам TextView: тогда он расширяет и свою область обрезки на размер свечения
            float radius = fine ? fineRadius : UI.HAZE_RADIUS;
            setShadowLayer(want ? radius * s : 0, 0, 0, want ? fine ? UI.HAZE_FINE : UI.HAZE : 0);
            if (fine) super.setTextColor(shown(base));
            post(this::invalidate);
        }
        if (haze && fine && getLayout() != null) {
            drawFineHaze(c);
            getPaint().clearShadowLayer();      // буквы — без тени, поверх готовой дымки
        }
        super.onDraw(c);
    }

    /**
     * У мелкой надписи свечение узкое и с одного раза выходит серым: повтор делает его темнее, не расширяя. Проходы дымки
     * рисуются до букв и без них (буквы почти прозрачны): иначе тень повтора ложится на уже нарисованные буквы и выгрызает
     * их края.
     */
    private void drawFineHaze(android.graphics.Canvas c) {
        android.text.Layout l = getLayout();
        android.graphics.Paint p = getPaint();
        int color = p.getColor();
        float r = fineRadius * s;
        p.setColor(0x01FFFFFF);
        p.setShadowLayer(r, 0, 0, UI.HAZE_FINE);
        c.save();
        c.clipRect(getScrollX() - r, getScrollY() - r, getScrollX() + getWidth() + r, getScrollY() + getHeight() + r);
        c.translate(getCompoundPaddingLeft(), getBaseline() - l.getLineBaseline(0));
        for (int i = 0; i < UI.HAZE_FINE_PASSES; i++) l.draw(c);
        c.restore();
        p.setColor(color);
    }
}
