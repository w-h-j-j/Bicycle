package com.hjst.gather.fragments;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;

import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogSoundPickBinding;

/**
 * 声音页的提示音选择弹窗（点声音页 13 行中的任意一行弹出）。
 *
 * <p>形态是「贴屏幕底部的通栏弹层」，但用的是 {@code windowIsFloating=false} 的普通
 * {@link Dialog}（theme 见 {@code SettingsSheetDialog}），不是 AlertDialog 也不是 BottomSheetDialog：
 * <ul>
 *   <li>窗口铺满整屏，面板在根 FrameLayout 里 {@code layout_gravity=bottom} + {@code match_parent} 宽，
 *       所以第一帧就是满宽的。AlertDialog 不行：它 {@code show()} 时会走 setupWindow()，
 *       用主题的 {@code abc_dialog_min_width_*} 重算宽度，把外部 {@code setLayout(MATCH_PARENT)} 覆盖掉，
 *       表现就是刚弹出来时左右各留一条白边、随后才撑满。</li>
 *   <li>遮罩是布局里自己画的一层 {@code sheet_mask}（{@code set_scrim}），不是窗口 dim。
 *       这样面板外的区域仍在窗口内，点击收得到，退场也才能先播滑出动画再真正关窗。</li>
 *   <li>进出场一律属性动画（{@code ViewPropertyAnimator} 驱动 translationY / alpha），
 *       没有 res/anim 补间、也没挂 windowAnimation。</li>
 * </ul>
 *
 * <p>内容随被点而变：标题 = 场景名，「默认」行副文案 = 该场景的默认音频文件名。
 * 三行里只有「关闭 / 默认」是单选，「自定义」点的是展开/收起（箭头换向 + 露出说明段和文件列表容器）；
 * 面板高度随内容自己变（窗口是满屏的，不需要重设 LayoutParams），内容超过屏高时由面板内 ScrollView 滚动。
 *
 * <p>只管界面：真正的音频播放（点喇叭试听）、/sdcard/ringtones 扫描、选中落库与下发都属业务，
 * 本类只把「选了哪一档」通过 {@link OnPickListener} 报出去，文件列表容器由业务往里面 addView。
 */
public class SoundPickSheet {

    private static final String TAG = "SoundPickSheet";

    /** 档位：与弹窗里前两行一一对应，「自定义」不占档位（它是展开区） */
    public static final int OPT_OFF = 0;
    public static final int OPT_DEFAULT = 1;

    /** 进弹窗时的初选档：截图里默认是选中状态 */
    private static final int OPT_CHECKED_DEFAULT = OPT_DEFAULT;

    /** 进/出场时长：入场稍长给滑入感，出场干脆，避免关窗拖沓 */
    private static final long ANIM_IN_MS = 240;
    private static final long ANIM_OUT_MS = 180;

    private final DialogSoundPickBinding binding;
    private final Dialog dialog;
    /** 面板与遮罩：进出场就是动这两个 view 的 translationY / alpha */
    private final View panel;
    private final View mask;
    /** 位移起点兜底值：面板还没测量完时（height=0）按整屏高推出去，保证首帧看不见 */
    private final int screenHeight;

    private int checkedOption = -1;
    private boolean customExpanded;
    /** 滑出动画进行中：此期间再点遮罩/返回键不重复起动画，也不让系统直接关窗 */
    private boolean closing;
    private OnPickListener pickListener;

    /**
     * @param title       场景名，直接用作弹窗标题（如「返回」）
     * @param defaultFile 该场景的默认音频文件名，填进「默认」行的副文案
     */
    public SoundPickSheet(Context context, String title, String defaultFile) {
        binding = DialogSoundPickBinding.inflate(LayoutInflater.from(context));
        binding.tvSheetTitle.setText(title);
        binding.tvDefaultFile.setText(defaultFile);
        panel = binding.sheetPanel;
        mask = binding.sheetMask;
        screenHeight = context.getResources().getDisplayMetrics().heightPixels;

        dialog = new Dialog(context, R.style.SettingsSheetDialog);
        dialog.setContentView(binding.getRoot());
        Window window = dialog.getWindow();
        if (window != null) {
            // 主题里已把窗口底设透明，这里再兜一次，避免个别 ROM 仍带一层系统白底
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        // 返回键自己接（见下面 setOnKeyListener），否则系统会直接关窗、滑出动画播不上
        dialog.setCancelable(false);

        // 首帧就得在屏幕外：show() 到第一帧绘制之间没有回调可插，只能预先推开
        mask.setAlpha(0f);
        panel.setTranslationY(screenHeight);

        dialog.setOnShowListener(dialogInterface -> playEnterAnim());
        // 返回键只在抬起时接一次，按下/长按都交回系统（避免重复起动画）
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                dismiss();
                return true;
            }
            return false;
        });

        initView();
    }

    private void initView() {

        //关闭 / 默认：整行点击切选中档（RadioButton 自身不可点，样式里已关）
        binding.optOff.setOnClickListener(v -> applyCheck(OPT_OFF));
        binding.optDefault.setOnClickListener(v -> applyCheck(OPT_DEFAULT));

        //自定义：点整行展开/收起，不当单选档处理
        binding.rowCustom.setOnClickListener(v -> toggleCustom());

        binding.btnPreviewDefault.setOnClickListener(v -> {
            //试听默认提示音：业务待接
        });

        //点遮罩关闭（面板外区域也在本窗口内，所以这个点击收得到）
        mask.setOnClickListener(v -> dismiss());

        applyCheck(OPT_CHECKED_DEFAULT);
    }

    /** 入场：遮罩淡入 + 面板从屏幕下沿滑到贴底位置 */
    private void playEnterAnim() {
        // 面板实测高度就是它自己的「一个身位」，按身位推开比按屏高更贴合滑入观感
        float from = panel.getHeight() > 0 ? panel.getHeight() : screenHeight;
        panel.setTranslationY(from);

        mask.animate().alpha(1f)
                .setDuration(ANIM_IN_MS)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        panel.animate().translationY(0f)
                .setDuration(ANIM_IN_MS)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .start();
    }

    /** 出场：原路滑回屏幕下沿，动画结束才真正关窗（所以窗口底主题里不能带 dim，否则遮罩会先没） */
    public void dismiss() {
        if (!dialog.isShowing()) return;
        if (closing) return;
        closing = true;

        float to = panel.getHeight() > 0 ? panel.getHeight() : screenHeight;
        mask.animate().alpha(0f)
                .setDuration(ANIM_OUT_MS)
                .setInterpolator(new AccelerateInterpolator())
                .start();
        panel.animate().translationY(to)
                .setDuration(ANIM_OUT_MS)
                .setInterpolator(new AccelerateInterpolator())
                .withEndAction(() -> {
                    closing = false;
                    dialog.dismiss();
                })
                .start();
    }

    /** 不等动画直接关：页面销毁时用（视图都要没了，播动画没有意义，还会漏 WindowLeaked） */
    public void dismissImmediate() {
        panel.animate().cancel();
        mask.animate().cancel();
        closing = false;
        if (dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    /** 切选中档： RadioButton 的两态图由 state_checked 自动换，这里只保证两档互斥 */
    private void applyCheck(int option) {
        if (option == checkedOption) return;
        checkedOption = option;

        binding.rbOff.setChecked(option == OPT_OFF);
        binding.rbDefault.setChecked(option == OPT_DEFAULT);

        if (pickListener != null) {
            pickListener.onPick(option);
        }
    }

    /** 展开/收起自定义区：换箭头方向，面板高度随内容自己变（窗口满屏，无需重设 LayoutParams） */
    private void toggleCustom() {
        customExpanded = !customExpanded;

        binding.zoneCustom.setVisibility(customExpanded ? View.VISIBLE : View.GONE);
        binding.ivCustomArrow.setImageResource(customExpanded
                ? R.drawable.ic_expand_less : R.drawable.ic_expand_more);
        binding.ivCustomArrow.setContentDescription(customExpanded
                ? "收起自定义音频列表" : "展开自定义音频列表");
    }

    /** 自定义文件列表容器：本类不造数据，业务把音频文件名扫出来后往这里 addView */
    public LinearLayout getCustomListContainer() {
        return binding.listCustom;
    }

    public void setOnPickListener(OnPickListener listener) {
        pickListener = listener;
    }

    /** 当前选中的档位（{@link #OPT_OFF} / {@link #OPT_DEFAULT}），供业务回写落库 */
    public int getCheckedOption() {
        return checkedOption;
    }

    public void show() {
        dialog.show();
    }

    public boolean isShowing() {
        return dialog.isShowing();
    }

    /** 选中档变化回调：只报「选了哪一档」，静音策略/落库/下发由业务实现 */
    public interface OnPickListener {
        void onPick(int option);
    }

}
