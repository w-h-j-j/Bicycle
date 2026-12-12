package com.hjst.gather.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.hjst.gather.R;

/**
 * WiFi 信号格自绘控件（截图绿色四格）：底部对齐、高度递增、圆角竖条。
 * level 0~4：i &lt; level 的格点亮（绿），其余淡绿占位。
 * 不引入自定义 attr：颜色/格数由代码设置，保持 attrs.xml 不动。
 */
public class WifiSignalBars extends View {

    private static final int BAR_COUNT = 4;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private int level;
    private int activeColor;
    private int inactiveColor;

    public WifiSignalBars(Context context) {
        super(context);
        init(context);
    }

    public WifiSignalBars(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public WifiSignalBars(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        activeColor = ContextCompat.getColor(context, R.color.wifi_signal_on);
        inactiveColor = ContextCompat.getColor(context, R.color.wifi_signal_off);
    }

    /** 设置点亮格数 0~4，越界自动夹取 */
    public void setLevel(int level) {
        int clamped = Math.max(0, Math.min(BAR_COUNT, level));
        if (this.level != clamped) {
            this.level = clamped;
            invalidate();
        }
    }

    /** 点亮色（弹窗/列表统一绿色，预留接口便于复用） */
    public void setActiveColor(int color) {
        this.activeColor = color;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth() - getPaddingLeft() - getPaddingRight();
        int h = getHeight() - getPaddingTop() - getPaddingBottom();
        if (w <= 0 || h <= 0) {
            return;
        }
        float gap = w * 0.14f;
        float barWidth = (w - gap * (BAR_COUNT - 1)) / BAR_COUNT;
        float radius = barWidth / 2f;
        for (int i = 0; i < BAR_COUNT; i++) {
            // 高度递增：最矮 35%，最高 100%，底部对齐
            float ratio = 0.35f + 0.65f * i / (BAR_COUNT - 1);
            float barHeight = h * ratio;
            float left = getPaddingLeft() + i * (barWidth + gap);
            float top = getPaddingTop() + h - barHeight;
            rect.set(left, top, left + barWidth, getPaddingTop() + h);
            paint.setColor(i < level ? activeColor : inactiveColor);
            canvas.drawRoundRect(rect, radius, radius, paint);
        }
    }
}