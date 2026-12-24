package ru.queuejw.lumetro.web;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * v7.44: 新闻列表顶部下拉刷新容器（B 站风格）。
 * 仅在启用（新闻 tab）时、内部 ScrollView 已滚动到顶部且手指向下拖动，
 * 才显示顶部提示并在越过阈值后触发刷新；其它 tab 完全透传，不改变点击/长按/滚动行为。
 */
public final class NewsPullRefresh extends LinearLayout {
    private final ScrollView scroll;
    private final TextView header;
    private final int touchSlop;
    private final int threshold;
    private final int headerHeight;
    private Runnable onRefresh;
    private boolean enabled = false;
    private boolean pulling = false;
    private boolean decided = false;
    private boolean refreshing = false;
    private float startX, startY, lastY, pull = 0f;

    public NewsPullRefresh(Context c, ScrollView scroll) {
        super(c);
        setOrientation(VERTICAL);
        this.scroll = scroll;
        header = new TextView(c);
        header.setGravity(Gravity.CENTER);
        header.setTextColor(0xFF92929B);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        header.setBackgroundColor(0xFF0C0C0E);
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        threshold = dp(c, 64);
        headerHeight = dp(c, 38);
        addView(header, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));
        addView(scroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    public void setOnRefreshListener(Runnable r) { onRefresh = r; }

    public void setPullEnabled(boolean on) {
        enabled = on;
        if (!on) {
            pulling = false;
            refreshing = false;
            pull = 0f;
            setHeight(0);
            header.setText("");
        }
    }

    public void setHeaderBackground(Drawable bg) {
        if (bg != null) header.setBackgroundDrawable(bg);
    }

    public void setHeaderTextColor(int color) { header.setTextColor(color); }

    public boolean isRefreshing() { return refreshing; }

    /** 刷新完成（成功或失败）时收起提示条。 */
    public void finishRefresh() {
        refreshing = false;
        pull = 0f;
        animateHeight(0, "");
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (!enabled || refreshing) return super.dispatchTouchEvent(ev);
        final int a = ev.getActionMasked();
        final float x = ev.getX(), y = ev.getY();
        if (a == MotionEvent.ACTION_DOWN) {
            startX = x; startY = y; lastY = y;
            decided = false;
            pulling = false;
            return super.dispatchTouchEvent(ev);
        }
        if (a == MotionEvent.ACTION_MOVE) {
            if (!decided) {
                float dy = y - startY, dx = x - startX;
                if (Math.abs(dy) <= touchSlop && Math.abs(dx) <= touchSlop) {
                    return super.dispatchTouchEvent(ev);
                }
                decided = true;
                int shown = header.getLayoutParams() == null ? 0 : header.getLayoutParams().height;
                // 仅「列表在顶部 + 纵向向下拖」或「提示条已展开 + 上滑收回」才接管
                if (Math.abs(dx) > Math.abs(dy)) return super.dispatchTouchEvent(ev);
                if (dy > 0 && scroll.getScrollY() > 0) return super.dispatchTouchEvent(ev);
                if (dy < 0 && shown <= 0) return super.dispatchTouchEvent(ev);
                pulling = true;
                // 取消已下发给子 View 的 DOWN（长按/点击定时器），避免下拉误弹新闻菜单
                MotionEvent cancel = MotionEvent.obtain(ev);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
            }
            if (pulling) {
                float delta = y - lastY;
                lastY = y;
                pull = Math.max(0f, pull + delta * 0.5f);
                int h = Math.min(headerHeight, Math.round(pull));
                setHeight(h);
                header.setText(pull >= threshold ? "↑ 释放刷新" : "↓ 下拉刷新");
                return true;
            }
            return super.dispatchTouchEvent(ev);
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            if (pulling) {
                pulling = false;
                if (a == MotionEvent.ACTION_UP && pull >= threshold) {
                    refreshing = true;
                    animateHeight(headerHeight, "⟳ 正在刷新…");
                    if (onRefresh != null) onRefresh.run();
                } else {
                    animateHeight(0, "");
                }
                return true;
            }
            return super.dispatchTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    private void setHeight(int h) {
        ViewGroup.LayoutParams lp = header.getLayoutParams();
        if (lp == null) return;
        lp.height = h;
        header.setLayoutParams(lp);
    }

    private void animateHeight(final int target, final String text) {
        final int from = header.getLayoutParams() == null ? 0 : header.getLayoutParams().height;
        header.setText(text);
        if (from == target) return;
        ValueAnimator va = ValueAnimator.ofInt(from, target);
        va.setDuration(160);
        va.addUpdateListener(animation -> setHeight((Integer) animation.getAnimatedValue()));
        va.start();
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
