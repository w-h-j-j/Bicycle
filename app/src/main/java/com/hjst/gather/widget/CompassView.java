package com.hjst.gather.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

import com.hjst.gather.R;

/**
 * 指南针罗盘控件 —— 纯绘制视图，不含任何传感器逻辑。
 *
 * <p>视觉结构自外向内分四层，全部由 {@link #onDraw(Canvas)} 一次绘制完成：</p>
 * <ol>
 *     <li><b>表盘底</b>：浅灰实心圆（{@code compass_dial_bg}），半径取 min(宽高)/2 再留 4% 边距。</li>
 *     <li><b>刻度与标注（随表盘旋转）</b>：先在旋转后的"表盘坐标系"里画好，再整体随方位角转动。
 *     刻度分三档——每 2° 一根的普通细刻度（浅灰 {@code #B4B4B4}）、
 *     每 30° 一根的中长刻度（中灰 {@code #9A9A9A}，与数字标注一一对应）、
 *     每 90° 一根的加粗长刻度（深灰 {@code #333}）；30° 整数倍位置另配灰色数字标注
 *     （跳过 0/90/180/270，因为那四处用 北/东/南/西 中文方位字）；四个基本方位字放在更靠内的 0.72 半径处。</li>
 *     <li><b>双头指针（同样随表盘旋转）</b>：红半永远对齐表盘上的“北”、灰半对齐“南”，
 *     与表盘构成同一刚体同向同角转动，中心叠一个青色圆点作转轴视觉点。</li>
 *     <li><b>顶部固定索引</b>：一枚不随表盘转动的青色小三角，代表"机头当前朝向"，
 *     读数时看它对准表盘上的哪个刻度/数字——这正是"表盘转、指针跟着 N 转、三角不动"的设计意图。</li>
 * </ol>
 *
 * <p>角度处理：外部只需通过 {@link #setAzimuth(float)} 喂入方位角（0°=正北、顺时针增大），
 * 控件内部用 {@code easeRunnable} 每帧按最短弧向目标角缓动逼近，既消除传感器原始抖动，
 * 又保证跨 0°/360° 时走短弧、不会整圈回抽；角度收敛后动画自动停摆以省电。</p>
 */
public class CompassView extends View {

    /** 缓动系数：每帧向目标角度逼近的比例，越小越顺滑、滞后越明显 */
    private static final float EASE_FACTOR = 0.18f;
    /** 角度归一化到 [0, 360) */
    private static final float FULL_CIRCLE = 360f;

    /** 目标方位角：由 setAzimuth 写入，代表"希望表盘转到的角度" */
    private float targetAzimuth = 0f;
    /** 当前渲染角度：缓动逐帧向 targetAzimuth 逼近，onDraw 实际使用它 */
    private float currentAzimuth = 0f;
    /**
     * 缓动动画：每帧把 currentAzimuth 向 targetAzimuth 推进 EASE_FACTOR 比例并重绘。
     * 走"最短角差"而非直接赋值，得到连续跟手又不抖的转动；角度基本收敛（差值 &lt;0.05°）后
     * 直接对齐并 return（不再 postDelayed），让动画自然停摆、空闲时零开销。
     */
    private final Runnable easeRunnable = new Runnable() {
        @Override
        public void run() {
            float diff = shortestDelta(currentAzimuth, targetAzimuth);
            if (Math.abs(diff) < 0.05f) {          // 已足够接近：吸附到目标并停止循环
                currentAzimuth = targetAzimuth;
                invalidate();
                return;
            }
            currentAzimuth = normalize(currentAzimuth + diff * EASE_FACTOR);
            invalidate();
            postDelayed(this, 16);                 // ~60fps，下一帧继续逼近
        }
    };

    // ===== 画笔（颜色统一取自 colors.xml 的 compass_* 系列） =====
    private final Paint dialPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickMinorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickMediumPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickMajorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint numberPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needleNorthPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needleSouthPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path needleNorthPath = new Path();
    private final Path needleSouthPath = new Path();

    /**
     * 三个标准 View 构造：代码创建走第一个，XML inflate 走后两个；
     * 均统一调用 {@link #init(Context)} 初始化画笔，保证任何实例化路径配置一致。
     */
    public CompassView(Context context) {
        super(context);
        init(context);
    }

    public CompassView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public CompassView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    /**
     * 初始化各画笔：尺寸相关量统一乘 density 转成像素，确保不同 dpi 视觉一致；
     * 所有文本画笔设 {@code Align.CENTER}，后续即可按"中心点坐标"直接落字，免去手算字宽。
     *
     * @param context 用于读取 colors.xml 颜色与屏幕 density
     */
    private void init(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        int minorColor = context.getColor(R.color.compass_needle_south);
        int majorColor = context.getColor(R.color.compass_text_dark);

        dialPaint.setColor(context.getColor(R.color.compass_dial_bg));
        dialPaint.setStyle(Paint.Style.FILL);

        tickMinorPaint.setColor(minorColor);
        tickMinorPaint.setStrokeWidth(1f * density);

        // 标数字的 30° 位置：颜色比细刻度深一档、线稍粗，长度介于两者之间
        tickMediumPaint.setColor(context.getColor(R.color.compass_text_gray));
        tickMediumPaint.setStrokeWidth(1.8f * density);

        tickMajorPaint.setColor(majorColor);
        tickMajorPaint.setStrokeWidth(2.5f * density);

        labelPaint.setColor(majorColor);
        labelPaint.setTextSize(22f * density);
        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setFakeBoldText(true);

        numberPaint.setColor(context.getColor(R.color.compass_text_gray));
        numberPaint.setTextSize(11f * density);
        numberPaint.setTextAlign(Paint.Align.CENTER);

        needleNorthPaint.setColor(context.getColor(R.color.compass_needle_north));
        needleNorthPaint.setStyle(Paint.Style.FILL);

        needleSouthPaint.setColor(minorColor);
        needleSouthPaint.setStyle(Paint.Style.FILL);

        accentPaint.setColor(context.getColor(R.color.compass_accent));
    }

    // ==================== 对外接口 ====================

    /**
     * 喂入方位角（0°=正北，顺时针增大），触发一次向目标角度的最短路径缓动。
     * 内部自带节流（removeCallbacks + post），外部按传感器回调频率直接调用即可，无需额外限频。
     *
     * @param azimuth 原始方位角，可任意大小/正负，内部会归一化到 [0,360)
     */
    public void setAzimuth(float azimuth) {
        targetAzimuth = normalize(azimuth);
        removeCallbacks(easeRunnable);
        post(easeRunnable);
    }

    // ==================== 绘制 ====================

    /**
     * 强制测量为正方形：取宽高中较小值作边长，保证圆形表盘在任意容器（含 match_parent + weight）
     * 下都不被拉伸成椭圆；控件内部所有几何均以该正方形计算。
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // 正方形：取宽高中较小值，避免表盘在扁容器里被拉伸
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        int size = Math.min(width, height);
        setMeasuredDimension(size, size);
    }

    /**
     * 一次性绘制整个罗盘。坐标系约定：屏幕正上方为 0°，角度顺时针增大；
     * 因此某方位角 bearing 对应的单位方向为 (sin, -cos)——x 用 sin（右为正）、
     * y 用 -cos（上为正，屏幕 y 轴向下故取负）。下面四段自外向内叠加。
     *
     * @param canvas 宿主画布
     */
    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        // 圆心与可用半径：min(cx,cy) 再收 4% 给顶部索引三角和刻度外圈留出边距
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float radius = Math.min(cx, cy) * 0.96f;
        float density = getResources().getDisplayMetrics().density;

        // ===== 1. 表盘底：浅灰实心圆 =====
        canvas.drawCircle(cx, cy, radius, dialPaint);

        // ===== 2. 刻度 + 数字 + 方位字母：先旋转到"表盘坐标系"再绘制 =====
        // 用 -currentAzimuth 旋转：方位角增大时表盘逆时针转，等效于"北朝机头反方向移动"，
        // 与第 3 段指针使用同一角度符号，确保表盘和指针像刚体一样同向同角转动。
        canvas.save();
        canvas.rotate(-currentAzimuth, cx, cy);
        // 每 2° 一根刻度，按"基本方位 > 数字位置 > 普通"三档分别决定长度与画笔
        for (int deg = 0; deg < 360; deg += 2) {
            boolean major = deg % 90 == 0;              // 四个基本方位：最长最粗最深
            // 标了数字的 30° 位置（排除四个基本方位）：用中长、中灰刻度与数字呼应
            boolean numbered = !major && deg % 30 == 0;
            float rad = (float) Math.toRadians(deg);
            // 屏幕正上方为 0°：刻度起点从圆心向上量取
            float sin = (float) Math.sin(rad);
            float cos = (float) Math.cos(rad);
            float outer = radius * 0.98f;               // 所有刻度外端齐平于刻度圈
            // inner 越小、刻度越长：基本方位(0.88) > 数字位(0.905) > 普通(0.93)
            float inner = major ? radius * 0.88f
                    : numbered ? radius * 0.905f
                    : radius * 0.93f;
            canvas.drawLine(cx + sin * inner, cy - cos * inner,
                    cx + sin * outer, cy - cos * outer,
                    major ? tickMajorPaint : (numbered ? tickMediumPaint : tickMinorPaint));
        }
        // 数字标注：每 30° 一个，落在刻度圈内 0.80 半径处；跳过 0/90/180/270（那几处用中文方位字）
        for (int deg = 0; deg < 360; deg += 30) {
            if (deg % 90 == 0) continue;
            drawDialNumber(canvas, cx, cy, radius * 0.80f, deg, String.valueOf(deg));
        }
        // 四个基本方位字（中文）：放在比数字更靠内的 0.72 半径，避免与数字/刻度拥挤
        drawDialLabel(canvas, cx, cy, radius * 0.72f, 0f, "北");//N
        drawDialLabel(canvas, cx, cy, radius * 0.72f, 90f, "东");//E
        drawDialLabel(canvas, cx, cy, radius * 0.72f, 180f, "南");//S
        drawDialLabel(canvas, cx, cy, radius * 0.72f, 270f, "西");//W
        canvas.restore();

        // ===== 3. 双头指针：同样按 -currentAzimuth 取角，使红半永远压在表盘 N 上 =====
        // 与表盘用同一角度符号，指针和表盘相对静止、一起转，视觉上"红针指北"恒定成立。
        float northRad = (float) Math.toRadians(-currentAzimuth);
        float sinN = (float) Math.sin(northRad);
        float cosN = (float) Math.cos(northRad);
        float needleLen = radius * 0.58f;   // 单半（北或南）从圆心到尖端的长度
        float needleWide = radius * 0.11f;  // 指针根部半宽，决定菱形胖瘦
        // 北半（红）三角：尖端沿方向轴外推 needleLen，底边两点沿垂直方向 ±needleWide
        needleNorthPath.rewind();
        needleNorthPath.moveTo(cx + sinN * needleLen, cy - cosN * needleLen);
        needleNorthPath.lineTo(cx + cosN * needleWide, cy + sinN * needleWide);
        needleNorthPath.lineTo(cx - cosN * needleWide, cy - sinN * needleWide);
        needleNorthPath.close();
        canvas.drawPath(needleNorthPath, needleNorthPaint);
        // 南半（灰）三角：方向轴整体取反（尖端朝 -方向），底边两点与北半共用
        needleSouthPath.rewind();
        needleSouthPath.moveTo(cx - sinN * needleLen, cy + cosN * needleLen);
        needleSouthPath.lineTo(cx + cosN * needleWide, cy + sinN * needleWide);
        needleSouthPath.lineTo(cx - cosN * needleWide, cy - sinN * needleWide);
        needleSouthPath.close();
        canvas.drawPath(needleSouthPath, needleSouthPaint);
        // 中心青点：盖住两半指针接缝，充当转轴视觉中心
        canvas.drawCircle(cx, cy, 6f * density, accentPaint);

        // ===== 4. 顶部固定索引：不随表盘转动的青色小三角，标示"机头朝向"读数基准 =====
        // 复用 needleSouthPath 画一个尖端贴住刻度圈外沿的等腰三角形即可，无需新建 Path。
        float idxW = 9f * density;
        float idxH = 14f * density;
        needleSouthPath.rewind();
        needleSouthPath.moveTo(cx, cy - radius - idxH * 0.2f);   // 尖端：略探出刻度圈
        needleSouthPath.lineTo(cx - idxW, cy - radius + idxH);   // 底左
        needleSouthPath.lineTo(cx + idxW, cy - radius + idxH);   // 底右
        needleSouthPath.close();
        canvas.drawPath(needleSouthPath, accentPaint);
    }

    /**
     * 在当前已旋转的表盘坐标系里绘制方位字母。
     *
     * @param dist       字母中心到圆心的距离
     * @param bearingDeg 字母方位角（0=北、顺时针增大）
     * @param text       字母内容
     * <p>落点用 (sin, -cos) 换算；因 drawText 以基线定位，这里再按 FontMetrics 的
     * (ascent+descent)/2 做竖直居中，让字母重心准确压在半径圆上。</p>
     */
    private void drawDialLabel(Canvas canvas, float cx, float cy,
                               float dist, float bearingDeg, String text) {
        float rad = (float) Math.toRadians(bearingDeg);
        float x = cx + (float) Math.sin(rad) * dist;
        float y = cy - (float) Math.cos(rad) * dist;
        Paint.FontMetrics fm = labelPaint.getFontMetrics();
        float offset = (fm.ascent + fm.descent) / 2f;
        canvas.drawText(text, x, y - offset, labelPaint);
    }

    /**
     * 在当前已旋转的表盘坐标系里绘制数字刻度（与方位字母同套几何，仅换用较小的 numberPaint）。
     *
     * @param dist       数字中心到圆心的距离
     * @param bearingDeg 数字对应的方位角（本控件为 30° 整数倍）
     * @param text       数字文本
     */
    private void drawDialNumber(Canvas canvas, float cx, float cy,
                                float dist, float bearingDeg, String text) {
        float rad = (float) Math.toRadians(bearingDeg);
        float x = cx + (float) Math.sin(rad) * dist;
        float y = cy - (float) Math.cos(rad) * dist;
        Paint.FontMetrics fm = numberPaint.getFontMetrics();
        float offset = (fm.ascent + fm.descent) / 2f;
        canvas.drawText(text, x, y - offset, numberPaint);
    }

    // ==================== 角度工具 ====================

    /** 把任意角度折叠归一化到 [0, 360)，负角补一整圈，供缓动与坐标换算统一使用 */
    private static float normalize(float deg) {
        deg = deg % FULL_CIRCLE;
        return deg < 0 ? deg + FULL_CIRCLE : deg;
    }

    /**
     * 计算 from → to 的最短带符号角差（结果落在 ±180 内）。
     * 先把差值归一化到 [0,360)，超过 180 则减 360 转成负值——这样从 350° 到 10°
     * 得到 +20°（走短弧顺转）而不是 -340°（整圈回抽），是缓动跟手不跳变的关键。
     */
    private static float shortestDelta(float from, float to) {
        float delta = normalize(to - from);
        return delta > 180f ? delta - FULL_CIRCLE : delta;
    }
}
