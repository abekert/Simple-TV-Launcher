package com.simpletvlauncher;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Стеклянные диалоги: меню действий и ввод текста. */
public class GlassDialog extends Dialog {
    public interface OnPick { void pick(int index); }
    public interface OnText { void text(String s); }

    private GlassDialog(Context c) { super(c, R.style.GlassDialog); }

    // Bluetooth живёт в том же Surface, что рабочий стол: без смены окон и OEM exit-перехода.
    private ViewGroup inlineHost;
    private View inlineView, previousFocus, initialFocus;
    private ViewGroup blockedView;
    private int focusMode;
    private android.content.DialogInterface.OnDismissListener inlineDismiss;
    private Backdrop backdrop;

    private void bindBackdrop(View v) {
        if (v instanceof GlassView) { ((GlassView) v).backdrop = backdrop; v.invalidate(); }
        else if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) bindBackdrop(group.getChildAt(i));
        }
    }

    void showIn(android.app.Activity activity) {
        inlineHost = (ViewGroup) activity.findViewById(android.R.id.content);
        previousFocus = activity.getCurrentFocus();
        // Пока верхний слой открыт, нижние слои вообще не участвуют в поиске фокуса.
        // Иначе removeView на мгновение выбирает VPN/плитку до восстановления previousFocus.
        // Стек LIFO: более глубокие слои уже заблокированы своими верхними соседями.
        blockedView = (ViewGroup) inlineHost.getChildAt(inlineHost.getChildCount() - 1);
        focusMode = blockedView.getDescendantFocusability();
        blockedView.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        ViewGroup content = (ViewGroup) getWindow().getDecorView().findViewById(android.R.id.content);
        View panel = content.getChildAt(0);
        ViewGroup.LayoutParams size = panel.getLayoutParams();
        content.removeView(panel);
        android.widget.FrameLayout overlay = new android.widget.FrameLayout(activity) {
            @Override public boolean dispatchKeyEvent(KeyEvent e) {
                // Back централизован в MainActivity: оба маршрута закрывают только верхний слой.
                if (ListCycle.key(list, e, listHasText)) return true;
                int key = e.getKeyCode();
                if (initialFocus instanceof EditText && initialFocus.hasFocus()
                        && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) return super.dispatchKeyEvent(e);
                if (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (e.getAction() == KeyEvent.ACTION_DOWN) {
                        int dir = new int[]{View.FOCUS_UP, View.FOCUS_DOWN, View.FOCUS_LEFT, View.FOCUS_RIGHT}[key-KeyEvent.KEYCODE_DPAD_UP];
                        View next = android.view.FocusFinder.getInstance().findNextFocus(this, findFocus(), dir);
                        if (next != null) next.requestFocus();
                    }
                    return true;
                }
                return super.dispatchKeyEvent(e);
            }
        };
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setFocusableInTouchMode(true);
        overlay.addView(panel, new android.widget.FrameLayout.LayoutParams(size.width, size.height, Gravity.CENTER));
        inlineView = overlay;
        inlineHost.addView(overlay, new ViewGroup.LayoutParams(-1, -1));
        if (list != null) for (int i = 0; i < list.getChildCount(); i++)
            if (list.getChildAt(i) instanceof GlassView) {
                ((GlassView) list.getChildAt(i)).instantFocus = true;
                list.getChildAt(i).setFocusableInTouchMode(true);
            }
        overlay.requestFocus();
        if (initialFocus != null) initialFocus.requestFocus();
        else if (list != null && list.getChildCount() != 0) list.getChildAt(listHasText ? 1 : 0).requestFocus();
        overlay.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            public boolean onPreDraw() {
                overlay.getViewTreeObserver().removeOnPreDrawListener(this);
                if (list != null) for (int i = 0; i < list.getChildCount(); i++)
                    if (list.getChildAt(i) instanceof GlassView) {
                        GlassView row = (GlassView) list.getChildAt(i);
                        row.applyFocusScale(); row.instantFocus = false;
                    }
                return true;
            }
        });
    }

    @Override public void setOnDismissListener(android.content.DialogInterface.OnDismissListener listener) {
        inlineDismiss = listener;
        super.setOnDismissListener(listener);
    }
    @Override public boolean isShowing() { return inlineView != null || super.isShowing(); }
    @Override public void dismiss() {
        if (inlineView == null) { super.dismiss(); return; }
        inlineHost.removeView(inlineView);
        inlineView = null;
        blockedView.setDescendantFocusability(focusMode);
        if (previousFocus != null && previousFocus.isAttachedToWindow()) previousFocus.requestFocus();
        if (inlineDismiss != null) inlineDismiss.onDismiss(this);
    }

    /** Список пунктов или кнопок окна (для циклической прокрутки); у ввода текста и PIN-кода его нет. */
    private LinearLayout list;
    private boolean listHasText;
    private TextView menuMessage;

    /** Сервисный текст над списком: без рамки, нажатий и фокуса пульта. */
    void setMenuMessage(String text) {
        if (menuMessage == null) {
            float s = UI.scale(getContext());
            menuMessage = UI.text(getContext(), "", 27 * s, 0xBBFFFFFF, GlassView.REG);
            menuMessage.setSingleLine(false);
            menuMessage.setMaxLines(2);
            menuMessage.setFocusable(false);
            menuMessage.setClickable(false);
            menuMessage.setPadding(Math.round(16 * s), Math.round(8 * s), Math.round(16 * s), Math.round(18 * s));
            LinearLayout holder = (LinearLayout) list.getParent().getParent();
            holder.setOrientation(LinearLayout.VERTICAL);
            holder.addView(menuMessage, 0, new LinearLayout.LayoutParams(-1, -2));
        }
        if (!android.text.TextUtils.equals(menuMessage.getText(), text)) menuMessage.setText(text);
        int visibility = text == null || text.isEmpty() ? View.GONE : View.VISIBLE;
        if (menuMessage.getVisibility() != visibility) menuMessage.setVisibility(visibility);
    }

    /** Обновляем живой список Bluetooth без закрытия окна и потери фокуса. */
    void updateMenuIcons(String[] items, int[] icons, OnPick cb) {
        updateMenuIcons(items, icons, null, cb);
    }

    void updateMenuIcons(String[] items, int[] icons, String[] keys, OnPick cb) {
        float s = UI.scale(getContext());
        int selected = list.indexOfChild(list.findFocus());
        Object key = selected < 0 ? null : list.getChildAt(selected).getTag();
        int wanted = selected;
        for (int i = 0; i < items.length; i++) {
            final int index = i;
            GlassView r;
            if (i < list.getChildCount()) r = (GlassView) list.getChildAt(i);
            else {
                r = row(getContext(), items[i], s);
                r.backdrop = backdrop;
                if (inlineHost != null) r.setFocusableInTouchMode(true);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.round(80 * s));
                lp.bottomMargin = Math.round(10 * s);
                list.addView(r, lp);
            }
            if (!android.text.TextUtils.equals(r.label, items[i]) || r.icon != icons[i]) {
                r.label = items[i]; r.icon = icons[i]; r.invalidate();
            }
            r.centerDots = true;
            r.setTag(keys == null ? null : keys[i]);
            if (key != null && keys != null && key.equals(keys[i])) wanted = i;
            r.setOnClickListener(v -> cb.pick(index));
        }
        while (list.getChildCount() > items.length) list.removeViewAt(list.getChildCount() - 1);
        View sv = (View) list.getParent();
        ViewGroup.LayoutParams lp = sv.getLayoutParams();
        int pitch = Math.round(90 * s);
        int height = Math.min(items.length * pitch + list.getPaddingTop(), 8 * pitch - Math.round(2 * s) + 2);
        if (lp.height != height) { lp.height = height; sv.setLayoutParams(lp); }
        if (wanted >= 0 && items.length > 0) {
            View target = list.getChildAt(Math.min(wanted, items.length - 1));
            if (!target.hasFocus()) target.requestFocus();
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        return ListCycle.key(list, e, listHasText) || super.dispatchKeyEvent(e);
    }

    private static GlassDialog base(Context c, String title, View body, float s, int widthRef) {
        final GlassDialog d = new GlassDialog(c);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.backdrop = c instanceof android.app.Activity ? Backdrop.capture((android.app.Activity) c) : null;
        d.bindBackdrop(body);
        final float cr = 40 * s;
        final android.graphics.Paint tp = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.RectF rr = new android.graphics.RectF();
        LinearLayout panel = new LinearLayout(c) {
            @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
                super.onLayout(changed, l, t, r, b);
                if (changed) { d.bindBackdrop(body); invalidate(); }
            }
            @Override protected void onDraw(android.graphics.Canvas cv) {
                float w = getWidth(), h = getHeight();
                rr.set(0, 0, w, h);
                tp.setStyle(android.graphics.Paint.Style.FILL);
                if (d.backdrop != null && d.backdrop.has()) {
                    d.backdrop.draw(this, cv, w, h, cr, false);
                    tp.setColor(d.backdrop.shade());
                } else tp.setColor(0xE61A1A1E);
                cv.drawRoundRect(rr, cr, cr, tp);
                if (UI.shade) {                  // светлые обои: стекло темнее, чтобы белый текст окна читался
                    tp.setColor(UI.SHADE_PANEL);
                    cv.drawRoundRect(rr, cr, cr, tp);
                }
                tp.setColor(0x12FFFFFF);
                cv.drawRoundRect(rr, cr, cr, tp);
                tp.setStyle(android.graphics.Paint.Style.STROKE);
                tp.setStrokeWidth(Math.max(2f, 2 * (cr / 40f)));
                tp.setColor(UI.shade ? UI.SHADE_FRAME : 0x44FFFFFF);
                rr.inset(tp.getStrokeWidth() / 2, tp.getStrokeWidth() / 2);
                cv.drawRoundRect(rr, cr, cr, tp);
            }
        };
        panel.setWillNotDraw(false);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(32 * s);
        panel.setPadding(pad, pad, pad, pad);
        TextView t = UI.text(c, title, 36 * s, 0xFFE6E0E9, GlassView.MED);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(64 * s));
        tl.bottomMargin = Math.round(14 * s);
        panel.addView(t, tl);
        panel.addView(body);
        d.setContentView(panel, new ViewGroup.LayoutParams(Math.round(widthRef * s) + 2 * pad, ViewGroup.LayoutParams.WRAP_CONTENT));
        Window w = d.getWindow();
        if (w != null) {
            w.setLayout(Math.round(widthRef * s) + 2 * pad, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
            w.setDimAmount(0.30f);
            LiquidGlass.watch(w);
        }
        return d;
    }

    private static GlassView row(Context c, String text, float s) {
        GlassView g = new GlassView(c);
        g.left = true;
        g.label = text;
        g.material = true;
        g.blurBack = true;
        g.radius = 16 * s;
        return g;
    }

    public static GlassDialog menu(Context c, String title, String[] items, final OnPick cb) {
        return menu(c, title, items, null, 0, cb);
    }

    /** Меню, где при открытии выбран пункт defIdx (например «Отмена» в подтверждении). */
    public static GlassDialog menu(Context c, String title, String[] items, int defIdx, final OnPick cb) {
        return menu(c, title, items, null, defIdx, cb);
    }

    /** Меню с цветными кружками слева (выбор цвета). */
    public static GlassDialog menu(Context c, String title, String[] items, int[] swatches, final OnPick cb) {
        return menu(c, title, items, swatches, 0, cb);
    }

    /** Меню со значками слева (типы Icons.*), например источники сигнала. */
    public static GlassDialog menuIcons(Context c, String title, String[] items, int[] icons, final OnPick cb) {
        return build(c, title, items, null, icons, 0, cb);
    }

    /** То же, но с фокусом на выбранном сейчас пункте. */
    public static GlassDialog menuIcons(Context c, String title, String[] items, int[] icons, int defIdx, final OnPick cb) {
        return build(c, title, items, null, icons, defIdx, cb);
    }

    public static GlassDialog menu(Context c, String title, String[] items, int[] swatches, final int defIdx, final OnPick cb) {
        return build(c, title, items, swatches, null, defIdx, cb);
    }

    private static GlassDialog build(Context c, String title, String[] items, int[] swatches, int[] icons, final int defIdx, final OnPick cb) {
        final float s = UI.scale(c);
        final LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        final GlassDialog[] ref = new GlassDialog[1];
        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            GlassView r = row(c, items[i], s);
            if (swatches != null) r.swatch = swatches[i];
            if (icons != null) r.icon = icons[i];
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    ref[0].dismiss();
                    cb.pick(idx);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(80 * s));
            lp.bottomMargin = Math.round(10 * s);
            col.addView(r, lp);
        }
        int room = UI.anim != Prefs.ANIM_NONE ? Math.round(16 * s) : 0;
        col.setPadding(room, room / 2, room, 0); col.setClipToPadding(false);
        // как в настройках: видны только целые строки, а пока в списке есть что дальше, за выбранной видно несколько следующих
        SnapList sv = new SnapList(c, col);
        int pitch = Math.round(80 * s) + Math.round(10 * s);
        int need = items.length * pitch + room / 2;
        // выбор цвета — окно во всю высоту списка (9 цветов помещаются на экране), остальные списки — до 8 строк.
        // К восьми строкам добавлен отступ над первой (у SnapList он есть и без отступа колонки) и 2 пикселя на округление
        int maxH = swatches != null ? need : 8 * pitch - Math.round(10 * s) + Math.round(8 * s) + 2;
        LinearLayout holder = new LinearLayout(c);
        holder.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.min(maxH, need)));
        ref[0] = base(c, title, holder, s, Math.max(760, Math.min(1500, title.length() * 21)));     // длинный заголовок — шире окно
        ref[0].list = col;
        ref[0].initialFocus = col.getChildAt(Math.max(0, Math.min(defIdx, col.getChildCount() - 1)));
        // фокус сразу стоит на нужном пункте, а не «нигде», пока не нажмёшь вниз
        ref[0].setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override public void onShow(android.content.DialogInterface d) {
                View v = ref[0].initialFocus;
                if (v != null) v.requestFocus();
            }
        });
        return ref[0];
    }
    /** Диалог с пояснением (текст) и кнопками под ним. */
    public static GlassDialog info(Context c, String title, String text, String[] buttons, final OnPick cb) {
        final float s = UI.scale(c);
        final LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = UI.text(c, text, 27 * s, 0xDDFFFFFF, GlassView.REG);
        tv.setSingleLine(false);
        tv.setMaxLines(30);
        tv.setEllipsize(null);
        tv.setLineSpacing(0, 1.15f);
        col.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final GlassDialog[] ref = new GlassDialog[1];
        for (int i = 0; i < buttons.length; i++) {
            final int idx = i;
            GlassView r = row(c, buttons[i], s);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { ref[0].dismiss(); cb.pick(idx); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(80 * s));
            lp.topMargin = Math.round(i == 0 ? 22 * s : 10 * s);
            col.addView(r, lp);
        }
        if (UI.anim != Prefs.ANIM_NONE) { col.setPadding(Math.round(16 * s), 0, Math.round(16 * s), 0); col.setClipToPadding(false); }
        ScrollView sv = new ScrollView(c);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipChildren(false);
        sv.addView(col);
        // после прокрутки кнопки перерисовываются: их фон зависит от места на экране (см. SnapList)
        sv.setOnScrollChangeListener((v, x, y, ox, oy) -> { for (int k = 0; k < col.getChildCount(); k++) col.getChildAt(k).invalidate(); });
        ref[0] = base(c, title, sv, s, 900);
        ref[0].list = col;
        ref[0].listHasText = true;
        ref[0].setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override public void onShow(android.content.DialogInterface d) {
                View v = col.getChildAt(1);
                if (v != null) v.requestFocus();
            }
        });
        return ref[0];
    }

    public static GlassDialog input(Context c, String title, String hint, String initial, final OnText cb) {
        final float s = UI.scale(c);
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        final EditText et = new EditText(c);
        et.setSingleLine(true);
        UI.crisp(et.getPaint());
        et.setHint(hint);
        et.setText(initial == null ? "" : initial);
        et.setSelection(et.getText().length());
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, 34 * s);
        et.setTextColor(0xFFFFFFFF);
        et.setHintTextColor(0x66FFFFFF);
        if (UI.contrast) {
            boolean fh = UI.fineScreen(c);
            et.setShadowLayer((fh ? UI.HAZE_FINE_RADIUS : UI.HAZE_RADIUS) * s, 0, 0, fh ? UI.HAZE_FINE : UI.HAZE);
        }
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setImeOptions(EditorInfo.IME_ACTION_DONE);
        GradientDrawable eb = new GradientDrawable();
        eb.setColor(0xFF2B2930);
        eb.setStroke(Math.max(2, Math.round(2 * s)), 0xFF938F99);
        eb.setCornerRadius(16 * s);
        et.setBackground(eb);
        int ep = Math.round(24 * s);
        et.setPadding(ep, ep / 2, ep, ep / 2);
        col.addView(et, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(88 * s)));

        final GlassDialog[] ref = new GlassDialog[1];
        GlassView ok = row(c, L.t("Готово"), s);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { ref[0].dismiss(); cb.text(et.getText().toString()); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(80 * s));
        lp.topMargin = Math.round(14 * s);
        col.addView(ok, lp);
        et.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                if (actionId == EditorInfo.IME_ACTION_DONE) { ref[0].dismiss(); cb.text(et.getText().toString()); return true; }
                return false;
            }
        });
        ref[0] = base(c, title, col, s, 900);
        ref[0].initialFocus = et;
        ref[0].getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        return ref[0];
    }

    public interface OnSeconds { void set(long sec); }

    /** Выбор интервала барабаном (см. IntervalPicker): OK на столбце переводит выделение на «Готово», «Назад» отменяет. Ноль выключает автосмену. */
    public static GlassDialog interval(Context c, String title, long seconds, final long minSec, final boolean online, final OnSeconds cb) {
        final float s = UI.scale(c);
        final GlassDialog[] ref = new GlassDialog[1];
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);

        final IntervalPicker.Wheel[] wheels = new IntervalPicker.Wheel[IntervalPicker.UNIT_SEC.length];
        final int[] start = IntervalPicker.split(seconds);
        LinearLayout line = new LinearLayout(c);
        line.setClipChildren(false);
        final TextView total = UI.text(c, "", 30 * s, 0xF2FFFFFF, GlassView.MED);
        total.setGravity(Gravity.CENTER);
        final Runnable showTotal = () -> {
            int[] v = new int[wheels.length];
            for (int i = 0; i < v.length; i++) v[i] = wheels[i].val;
            long sec = IntervalPicker.join(v);
            total.setText(L.t("Интервал: ") + (sec == 0 ? L.t("выкл") : IntervalPicker.format(sec)));
            total.setTextColor(sec > 0 && (sec < minSec || (online && sec < 300)) ? 0xFFFFC53D : 0xF2FFFFFF);
        };
        final Runnable save = () -> {
            int[] v = new int[wheels.length];
            for (int i = 0; i < v.length; i++) v[i] = wheels[i].val;
            long sec = IntervalPicker.join(v);
            if (sec > 0 && sec < minSec) {
                android.widget.Toast.makeText(c, L.t("Минимальный интервал — 5 секунд"), android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            ref[0].dismiss();
            cb.set(sec);
        };
        for (int i = 0; i < wheels.length; i++) {
            wheels[i] = new IntervalPicker.Wheel(c, L.t(IntervalPicker.HEADS[i]), IntervalPicker.MAX[i], start[i]);
            wheels[i].setId(View.generateViewId());
            wheels[i].changed = showTotal;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Math.round(310 * s), 1f);
            lp.setMargins(Math.round(7 * s), Math.round(8 * s), Math.round(7 * s), Math.round(8 * s));
            line.addView(wheels[i], lp);
        }
        col.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        showTotal.run();
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(52 * s));
        tl.topMargin = Math.round(8 * s);
        col.addView(total, tl);
        String[] notes = {L.t("▲▼ — значение, ◄► — столбец, OK — «Готово», «Назад» — отмена"),
                L.t("Для онлайн-обоев с Wallhaven не рекомендуется интервал меньше 5 минут,\nчтобы не превысить лимит обращений по API.")};
        for (int i = 0; i < notes.length; i++) {
            TextView n = UI.text(c, notes[i], 25 * s, i == 0 ? 0x99FFFFFF : 0xDDFFD27A, GlassView.REG);
            n.setSingleLine(false);
            n.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Math.round(8 * s);
            col.addView(n, lp);
        }

        // кнопки для касания; с пульта до них доходят вправо от последнего столбца
        LinearLayout buttons = new LinearLayout(c);
        buttons.setClipChildren(false);
        final GlassView ok = row(c, L.t("Готово"), s), cancel = row(c, L.t("Отмена"), s);
        ok.setId(View.generateViewId());
        cancel.setId(View.generateViewId());
        ok.setOnClickListener(v -> save.run());
        for (IntervalPicker.Wheel w : wheels) w.setOnClickListener(v -> ok.requestFocus());
        cancel.setOnClickListener(v -> ref[0].dismiss());
        for (GlassView b : new GlassView[]{ok, cancel}) {
            b.focusScale = 1.03f;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Math.round(80 * s), 1f);
            lp.setMargins(Math.round(7 * s), 0, Math.round(7 * s), 0);
            buttons.addView(b, lp);
        }
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = Math.round(20 * s);
        col.addView(buttons, bl);
        wheels[wheels.length - 1].setNextFocusRightId(ok.getId());
        ok.setNextFocusLeftId(wheels[wheels.length - 1].getId());
        ok.setNextFocusUpId(wheels[0].getId());
        cancel.setNextFocusUpId(wheels[wheels.length - 1].getId());

        ref[0] = base(c, title, col, s, 1180);
        ref[0].setOnShowListener(d -> {
            // выделение — на самом крупном заполненном столбце
            int first = 0;
            while (first < wheels.length - 1 && wheels[first].val == 0) first++;
            wheels[first].requestFocus();
        });
        return ref[0];
    }

    /** Проверка введённого PIN-кода: null — верно, иначе текст ошибки (диалог остаётся открытым). */
    public interface PinCheck { String check(String code); }

    private static class KeyCell extends GlassView {
        final boolean big;
        KeyCell(Context c, String t, boolean big) {
            super(c);
            label = t;
            this.big = big;
            material = true;
            blurBack = true;
            radius = 16 * UI.scale(c);
            focusScale = 1.05f;
        }
        @Override protected void drawContent(android.graphics.Canvas cv) {
            int w = getWidth(), h = getHeight();
            text(cv, label, w / 2f, h * (big ? 0.68f : 0.62f), h * (big ? 0.46f : 0.27f), isFocused() && !UI.tvos ? 0xFF1B1B22 : 0xF2FFFFFF,
                    big ? 1 : 2, android.graphics.Paint.Align.CENTER, w * 0.92f);
        }
    }

    /**
     * Ввод PIN-кода из 4 цифр прямо в окне лаунчера (без системной клавиатуры): цифры можно выбирать кнопками на экране
     * или набирать цифрами на пульте. Ввели четыре цифры — они проверяются; неверный код — надпись об ошибке, ввод заново.
     */
    public static GlassDialog pin(final Context c, String title, String hint, final PinCheck check, final Runnable ok) {
        final float s = UI.scale(c);
        final StringBuilder code = new StringBuilder();
        final boolean[] bad = {false};
        final String hintText = hint;
        final GlassDialog[] ref = new GlassDialog[1];

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        final TextView msg = UI.text(c, hint, 27 * s, 0xDDFFFFFF, GlassView.REG);
        msg.setGravity(Gravity.CENTER);
        col.addView(msg, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(44 * s)));

        final android.graphics.Paint dp = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final View dots = new View(c) {
            @Override protected void onDraw(android.graphics.Canvas cv) {
                float r = 13 * s, step = 58 * s, x0 = getWidth() / 2f - 1.5f * step, y = getHeight() / 2f;
                float sw = Math.max(2f, 2.5f * s), e = Math.max(1f, s);
                for (int i = 0; i < 4; i++) {
                    boolean full = i < code.length();
                    // обводка точки: снаружи, а у пустого кружка — ещё и изнутри
                    dp.setStyle(android.graphics.Paint.Style.STROKE);
                    dp.setStrokeWidth(e);
                    dp.setColor(UI.ICON_EDGE);
                    cv.drawCircle(x0 + i * step, y, r + (full ? 0 : sw / 2) + e / 2, dp);
                    if (!full) cv.drawCircle(x0 + i * step, y, r - sw / 2 - e / 2, dp);
                    dp.setStyle(full ? android.graphics.Paint.Style.FILL : android.graphics.Paint.Style.STROKE);
                    dp.setStrokeWidth(sw);
                    dp.setColor(bad[0] ? 0xFFFF7A6B : 0xFFFFFFFF);
                    cv.drawCircle(x0 + i * step, y, r, dp);
                }
            }
        };
        col.addView(dots, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(64 * s)));
        final int[] pending = {-1};
        final Runnable erase = new Runnable() {
            @Override public void run() {
                if (code.length() > 0) code.deleteCharAt(code.length() - 1);
                bad[0] = false;
                msg.setText(hintText);
                msg.setTextColor(0xDDFFFFFF);
                dots.invalidate();
            }
        };
        final Runnable digit = new Runnable() {
            @Override public void run() {
                if (bad[0]) { bad[0] = false; msg.setText(hintText); msg.setTextColor(0xDDFFFFFF); }
                if (code.length() < 4) code.append(pending[0]);
                dots.invalidate();
                if (code.length() < 4) return;
                String err = check.check(code.toString());
                if (err == null) {
                    ref[0].dismiss();
                    if (ok != null) ok.run();
                } else {
                    code.setLength(0);
                    bad[0] = true;
                    msg.setText(err);
                    msg.setTextColor(0xFFFF9A8A);
                    dots.invalidate();
                }
            }
        };

        final String[][] rows = {{"1", "2", "3"}, {"4", "5", "6"}, {"7", "8", "9"}, {L.t("Стереть"), "0", L.t("Отмена")}};
        final View[] cells = new View[12];
        for (int r = 0; r < 4; r++) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int k = 0; k < 3; k++) {
                final String t = rows[r][k];
                final boolean isDigit = t.length() == 1;
                KeyCell cell = new KeyCell(c, isDigit ? t : L.t(t), isDigit);
                cell.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (isDigit) { pending[0] = t.charAt(0) - '0'; digit.run(); }
                        else if (t.equals(rows[3][0])) erase.run();
                        else ref[0].dismiss();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Math.round(84 * s), 1f);
                lp.setMargins(Math.round(5 * s), Math.round(5 * s), Math.round(5 * s), Math.round(5 * s));
                row.addView(cell, lp);
                cells[r * 3 + k] = cell;
            }
            col.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        ref[0] = base(c, title, col, s, 540);
        ref[0].setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override public void onShow(android.content.DialogInterface d) { cells[4].requestFocus(); }
        });
        // цифры и «Стереть» с пульта
        ref[0].setOnKeyListener(new android.content.DialogInterface.OnKeyListener() {
            @Override public boolean onKey(android.content.DialogInterface d, int kc, KeyEvent e) {
                if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() != 0) return false;
                int n = -1;
                if (kc >= KeyEvent.KEYCODE_0 && kc <= KeyEvent.KEYCODE_9) n = kc - KeyEvent.KEYCODE_0;
                else if (kc >= KeyEvent.KEYCODE_NUMPAD_0 && kc <= KeyEvent.KEYCODE_NUMPAD_9) n = kc - KeyEvent.KEYCODE_NUMPAD_0;
                if (n >= 0) { pending[0] = n; digit.run(); return true; }
                if (kc == KeyEvent.KEYCODE_DEL || kc == KeyEvent.KEYCODE_FORWARD_DEL) { erase.run(); return true; }
                return false;
            }
        });
        return ref[0];
    }
}
