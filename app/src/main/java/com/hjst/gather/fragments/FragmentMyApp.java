package com.hjst.gather.fragments;

import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogAppSheetBinding;
import com.hjst.gather.databinding.FragmentMyAppBinding;
import net.sourceforge.pinyin4j.PinyinHelper;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

/**
 * 「APP」应用列表页：列出本机全部可启动应用，按名称首字母排序分组，长按行弹出操作面板。
 *
 * <p>界面结构（照截图还原，不自加索引条/计数/箭头等控件）：
 * <ul>
 *   <li>头部 = 图标块 + 「APP」标题，常驻不随正文滚动，与设置二级页同一套规格；</li>
 *   <li>正文 = RecyclerView 平铺「字母分组卡片」条目（一个首字母 = 一条条目）：
 *       首字母标题 + 一张淡紫圆角卡片，组内应用行由代码把 item_app_row 逐个 addView 进卡片，
 *       行之间通栏分隔线、末行不画。注意「一组必须是一条条目」：真机实测把组摊成
 *       「组首行 + 独立单行」两种 viewType 时，RecyclerView 拿的是复用池旧 Holder 的缓存高度，
 *       第三行既被卡片裁掉又漏成游离条目；整组在卡片内渲染则高度由卡片自己撑开，无此问题。</li>
 *   <li>长按任意应用行 → 贴底弹出操作面板（内部类 {@link AppSheet}，形态与 SoundPickSheet
 *       一致：非浮窗全屏 Dialog + 自绘遮罩 + translationY/alpha 属性动画），
 *       提供「应用信息」（跳系统详情页）与「卸载」（发系统卸载 Intent，确认在系统侧）。</li>
 * </ul>
 *
 * <p>数据在子线程加载：queryIntentActivities 与 getApplicationIcon 在应用多时耗时明显，
 * 放主线程会掉帧；结果经主线程 Handler 回投并重建列表。页面存活期间动态注册包增删广播，
 * 卸载/安装后列表自动重拉。首字母规则：英文名取首字符大写，
 * 中文名用 pinyin4j 取拼音首字母（多音字取库内常用读音），其余归「#」组。
 */
public class FragmentMyApp extends Fragment {

    private static final String TAG = "FragmentMyApp";

    /** 加载线程回投主线程用；视图销毁时清掉未执行的投递 */
    private Handler mainHandler;
    /** 应用加载线程：可被包广播重复拉起，退出页面不 join 也不中断（理由见 {@link #onDestroyView()}） */
    private Thread loadThread;
    private FragmentMyAppBinding binding;
    private AppAdapter adapter;
    /** 当前弹出的操作面板：同一时刻只允许一个，页面销毁时立即关窗防 WindowLeaked */
    private AppSheet sheet;
    /** 应用增删广播：卸载/安装后自动重拉列表 */
    private BroadcastReceiver packageReceiver;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_my_app, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        //底部按钮栏：返回键（与物理返回同路，交回 Activity 弹出回退栈）
        binding.btnBack.setOnClickListener(v -> requireActivity().onBackPressed());

        mainHandler = new Handler(Looper.getMainLooper());
        adapter = new AppAdapter();
        binding.rvApps.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.rvApps.setAdapter(adapter);
        registerPackageReceiver();

        loadAppsAsync();
    }

    /**
     * 监听应用安装/卸载广播，变化后重拉列表（系统卸载页、商店安装都发这三个广播）。
     * <p>用动态注册而非 Manifest 静态注册：只在页面存活期间收，不给后台添常驻组件；
     * 本应用 targetSdk 34，Android 14 起动态注册强制声明导出标志，系统广播走 NOT_EXPORTED；
     * 走 ContextCompat 是为了 minSdk23 上不碰 Context 新签名（RECEIVER_NOT_EXPORTED 要 API33+）。
     */
    private void registerPackageReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        // 包类广播只带 data Uri（package:xxx），必须声明 scheme 才能匹配到
        filter.addDataScheme("package");
        packageReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // 应用升级时系统会发 EXTRA_REPLACING=true 的 REMOVED+ADDED 成对广播，
                // 单条跳过，靠随后的 CHANGED 统刷一次，避免列表闪两下
                if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
                loadAppsAsync();
            }
        };
        ContextCompat.registerReceiver(requireContext(), packageReceiver, filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    public void onDestroyView() {
        // 广播与页面同生命周期：不反注册会泄漏 Fragment，且系统应用列表广播会投递给游离接收器
        if (packageReceiver != null) {
            requireContext().unregisterReceiver(packageReceiver);
            packageReceiver = null;
        }
        // 面板还开着就先关：窗口挂在正在销毁的 Activity 上，不关会 WindowLeaked
        if (sheet != null) {
            sheet.dismissImmediate();
            sheet = null;
        }
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
            mainHandler = null;
        }
        // 不 interrupt：子线程可能正阻塞在 PackageManager 调用里，打断无意义且会留中断标记给复用线程
        loadThread = null;
        adapter = null;
        binding = null;
        super.onDestroyView();
    }

    // ==================== 数据加载与分组 ====================

    /**
     * 子线程拉取应用清单，回主线程重建列表。
     * <p>isAdded 闸门：线程跑完时页面可能已退出，Fragment 脱离 Activity 后不能再碰 UI。
     */
    private void loadAppsAsync() {
        loadThread = new Thread(() -> {
            final List<AppGroup> groups = loadLaunchableApps();
            // 局部快照：跑完时 onDestroyView 可能已把字段置空，直接判字段再调会在 null 上 post
            final Handler handler = mainHandler;
            if (handler == null) return;
            handler.post(() -> {
                if (isAdded() && adapter != null) {
                    adapter.setGroups(groups);
                }
            });
        }, "FragmentMyApp-Load");
        loadThread.start();
    }

    /**
     * 枚举带启动器的应用（即桌面能看到图标的），排除本应用自身，并按名称排序分组。
     *
     * @return 按字母升序的分组清单；取不到上下文时为空列表
     */
    private List<AppGroup> loadLaunchableApps() {
        List<AppInfo> apps = new ArrayList<>();
        if (getContext() == null) return new ArrayList<>();
        PackageManager pm = requireContext().getPackageManager();
        // 只列有启动入口的应用，系统服务类不在截图范围内
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo info : pm.queryIntentActivities(launcher, 0)) {
            if (info.activityInfo == null || requireContext().getPackageName().equals(info.activityInfo.packageName)) {
                continue;
            }
            String name = info.loadLabel(pm).toString();
            Drawable icon;
            try {
                // 取应用级图标（启动器图标），个别异常兜透明底，避免一颗坏图标毁掉整表
                icon = pm.getApplicationIcon(info.activityInfo.packageName);
            } catch (PackageManager.NameNotFoundException e) {
                icon = null;
            }
            apps.add(new AppInfo(name, icon, info.activityInfo.packageName));
        }
        apps.add(new AppInfo("微信", getResources().getDrawable(R.drawable.radio_bike_on), "com.wwc2"));
        apps.add(new AppInfo("我们", getResources().getDrawable(R.drawable.radio_bike_on), "com.wwc2"));
        apps.add(new AppInfo("微博", getResources().getDrawable(R.drawable.radio_bike_on), "com.wwc2"));
        apps.add(new AppInfo("酷狗", getResources().getDrawable(R.drawable.radio_bike_on), "com.wwc2"));
        apps.add(new AppInfo("123", getResources().getDrawable(R.drawable.radio_bike_on), "com.wwc2"));
        apps.add(new AppInfo("345", getResources().getDrawable(R.drawable.radio_bike_on), "com.wwc2"));
        return groupByLetter(apps);
    }

    /**
     * 名称排序 + 首字母分组。
     *
     * @param apps 未排序的应用清单
     * @return 按字母升序的分组清单（TreeMap 保证键序；「#」排最前，与截图未涉及、按惯例处理）
     */
    private List<AppGroup> groupByLetter(List<AppInfo> apps) {
        // 中文 locale 的 Collator：英文名按字母序，中文名按拼音序
        Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(apps, (a, b) -> collator.compare(a.name, b.name));

        TreeMap<String, AppGroup> letterMap = new TreeMap<>();
        for (AppInfo app : apps) {
            String letter = firstLetter(app.name);
            AppGroup group = letterMap.get(letter);
            if (group == null) {
                group = new AppGroup(letter);
                letterMap.put(letter, group);
            }
            group.apps.add(app);
        }
        return new ArrayList<>(letterMap.values());
    }

    /**
     * 取应用名的分组首字母：
     * ASCII 字母直接大写；汉字用 pinyin4j 转拼音取声母（多音字取库内排首的常用读音，
     * 如「长」→CHANG2、「重」→ZHONG4，与通讯录分组惯例一致）；
     * 数字、符号及非 CJK 基本区字符统一归「#」。
     */
    private static String firstLetter(String name) {
        if (name == null || name.isEmpty()) return "#";
        char c = name.charAt(0);
        if (c < 'A') return "#";                       // 数字、符号、空白
        if (c <= 'Z' || (c >= 'a' && c <= 'z')) {      // 英文：统一大写归组
            return String.valueOf(Character.toUpperCase(c));
        }
        // 库默认输出带声调数字的拼音数组（如「应」→YING1/YING4，首项即常用读音），
        // 非汉字字符返回 null，直接归「#」
        String[] pinyin = PinyinHelper.toHanyuPinyinStringArray(c);
        if (pinyin == null || pinyin.length == 0) return "#";
        char letter = Character.toUpperCase(pinyin[0].charAt(0));
        return letter >= 'A' && letter <= 'Z' ? String.valueOf(letter) : "#";
    }

    // ==================== Adapter ====================

    /** 分组卡片列表适配器：一条目 = 一个字母分组（整组行都渲染在卡片内） */
    private class AppAdapter extends RecyclerView.Adapter<GroupHolder> {

        private final List<AppGroup> groups = new ArrayList<>();

        /** 重建分组清单（加载线程回主线程后调用） */
        void setGroups(List<AppGroup> newGroups) {
            groups.clear();
            groups.addAll(newGroups);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public GroupHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new GroupHolder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_app_group, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull GroupHolder holder, int position) {
            AppGroup group = groups.get(position);
            holder.letter.setText(group.letter);
            // 回收复用后必须整组重建，否则上一组的行会残留；组内行全部 addView 进卡片，
            // 条目高度由卡片自己撑开，不存在多 viewType 摊平时的缓存高度错位
            holder.card.removeAllViews();
            int size = group.apps.size();
            for (int i = 0; i < size; i++) {
                View itemView = LayoutInflater.from(holder.card.getContext())
                        .inflate(R.layout.item_app_row, holder.card, false);
                bindAppRow(itemView, group.apps.get(i), i == size - 1);
                holder.card.addView(itemView);
            }
        }

        @Override
        public int getItemCount() {
            return groups.size();
        }

        /** 行内容绑定与点击/长按接线（卡片内每一行都走这套逻辑） */
        private void bindAppRow(View itemView, AppInfo app, boolean isLastInGroup) {
            ((ImageView) itemView.findViewById(R.id.iv_app_icon)).setImageDrawable(app.icon);
            ((TextView) itemView.findViewById(R.id.tv_app_name)).setText(app.name);
            // 组内末行不画分隔线（卡片底部圆角内多一条线会顶到边）
            itemView.findViewById(R.id.row_divider).setVisibility(isLastInGroup ? View.GONE : View.VISIBLE);
            itemView.setOnClickListener(v -> launchApp(app));
            itemView.setOnLongClickListener(v -> {
                showAppSheet(app);
                return true;    // 消费事件，不再触发点击
            });
        }
    }

    /** 组条目：字母标题 + 卡片容器（组内全部应用行由绑定时 addView 进来） */
    private static class GroupHolder extends RecyclerView.ViewHolder {
        final TextView letter;
        final LinearLayout card;

        GroupHolder(@NonNull View itemView) {
            super(itemView);
            letter = itemView.findViewById(R.id.tv_letter);
            card = itemView.findViewById(R.id.app_card);
        }
    }

    // ==================== 行操作 ====================

    /** 点行启动应用；个别应用拿不到启动 Intent 时静默跳过 */
    private void launchApp(AppInfo app) {
        Intent intent = requireContext().getPackageManager().getLaunchIntentForPackage(app.packName);
        if (intent != null) {
            startActivity(intent);
        }
    }

    /** 长按弹面板：先立即关掉上一个，避免连续长按叠窗 */
    private void showAppSheet(AppInfo app) {
        if (sheet != null) {
            sheet.dismissImmediate();
        }
        sheet = new AppSheet(app);
        sheet.show();
    }

    /** 跳系统「应用信息/详情」页；厂商 ROM 差异大，失败退到应用商店详情页 */
    private void openAppInfo(AppInfo app) {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", app.packName, null)));
        } catch (Exception e) {
            XLog.e(TAG + "   打开应用信息失败，退到市场详情页：" + e.getMessage());
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=" + app.packName)));
            } catch (Exception ignore) {
                // 无市场组件（采集器裁剪过），到此为止
            }
        }
    }

    /**
     * 发起系统卸载：系统自带确认页，这里不再自加确认弹窗。
     * <p>先查 FLAG_SYSTEM 直接拦掉系统应用（系统卸载页对它们只会报错），
     * 再校验存在可接收 ACTION_DELETE 的组件，避免无系统卸载器时抛 ActivityNotFound。
     */
    private void uninstallApp(AppInfo app) {
        try {
            ApplicationInfo info = requireContext().getPackageManager()
                    .getApplicationInfo(app.packName, 0);
            if ((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                toast("系统应用不支持卸载");
                return;
            }
        } catch (PackageManager.NameNotFoundException e) {
            toast("应用不存在");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + app.packName));
        if (intent.resolveActivity(requireContext().getPackageManager()) == null) {
            toast("本机没有可用的卸载入口");
            return;
        }
        startActivity(intent);
    }

    private void toast(String text) {
        if (getContext() == null) return;
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show();
    }

    // ==================== 数据模型 ====================

    /**
     * 一个可启动应用。
     * <p>icon 存 Drawable 而非原构造里的 int iconId：真实图标只能从 PackageManager 取，
     * 且已在子线程加载好，绑定时直接 setImageDrawable。
     */
    public class AppInfo {
        public String name;
        public Drawable icon;
        public String packName;

        AppInfo(String name, Drawable icon, String packName) {
            this.name = name;
            this.icon = icon;
            this.packName = packName;
        }
    }

    /** 同一首字母的应用组，apps 已按名称排好序 */
    public static class AppGroup {
        public final String letter;
        public final List<AppInfo> apps = new ArrayList<>();

        AppGroup(String letter) {
            this.letter = letter;
        }
    }

    // ==================== 长按操作面板 ====================

    /**
     * 长按应用行弹出的贴底操作面板（应用信息 / 卸载）。
     *
     * <p>形态与 SoundPickSheet 完全一致：{@code windowIsFloating=false} 的普通全屏 Dialog
     * （theme=SettingsSheetDialog），自绘遮罩 sheet_mask + 贴底面板 sheet_panel，
     * 进出场用属性动画（translationY / alpha），返回键接管后也先播滑出再关窗。
     * 选型原因（AlertDialog 首帧不满宽、BottomSheetDialog 拖拽行为多余）见 SoundPickSheet 类注释。
     */
    private class AppSheet {

        /** 进/出场时长：与声音页弹窗一致，入场给滑入感，出场干脆 */
        private static final long ANIM_IN_MS = 240;
        private static final long ANIM_OUT_MS = 180;

        private final DialogAppSheetBinding sheetBinding;
        private final Dialog dialog;
        private final View panel;
        private final View mask;
        private final int screenHeight;
        /** 滑出动画进行中：再点遮罩/返回键不重复起动画，也不让系统直接关窗 */
        private boolean closing;

        AppSheet(AppInfo app) {
            sheetBinding = DataBindingUtil.inflate(
                    LayoutInflater.from(requireContext()), R.layout.dialog_app_sheet, null, false);
            sheetBinding.tvSheetTitle.setText(app.name);
            sheetBinding.ivSheetIcon.setImageDrawable(app.icon);
            panel = sheetBinding.sheetPanel;
            mask = sheetBinding.sheetMask;
            screenHeight = getResources().getDisplayMetrics().heightPixels;

            dialog = new Dialog(requireContext(), R.style.SettingsSheetDialog);
            dialog.setContentView(sheetBinding.getRoot());
            Window window = dialog.getWindow();
            if (window != null) {
                // 主题已把窗口底设透明，这里再兜一次，避免个别 ROM 仍带一层系统白底
                window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            }
            // 返回键自己接（见 setOnKeyListener），否则系统直接关窗、滑出动画播不上
            dialog.setCancelable(false);

            // 首帧就得在屏幕外：show() 到第一帧绘制之间没有回调可插，只能预先推开
            mask.setAlpha(0f);
            panel.setTranslationY(screenHeight);

            dialog.setOnShowListener(d -> playEnterAnim());
            dialog.setOnKeyListener((d, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    dismiss();
                    return true;
                }
                return false;
            });

            // 点遮罩关闭（面板外区域也在本窗口内，点击收得到）
            mask.setOnClickListener(v -> dismiss());
            sheetBinding.btnAppInfo.setOnClickListener(v -> {
                dismiss();
                openAppInfo(app);
            });
            sheetBinding.btnUninstall.setOnClickListener(v -> {
                dismiss();
                uninstallApp(app);
            });
        }

        /** 入场：遮罩淡入 + 面板从屏幕下沿滑到贴底位置 */
        private void playEnterAnim() {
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

        /** 出场：原路滑回屏幕下沿，动画结束才真正关窗 */
        void dismiss() {
            if (!dialog.isShowing() || closing) return;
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

        /** 不等动画直接关：叠开新面板 / 页面销毁时用，防 WindowLeaked */
        void dismissImmediate() {
            panel.animate().cancel();
            mask.animate().cancel();
            closing = false;
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        }

        void show() {
            dialog.show();
        }
    }

}
