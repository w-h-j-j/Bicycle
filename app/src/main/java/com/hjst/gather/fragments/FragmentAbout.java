package com.hjst.gather.fragments;

import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentAboutBinding;

/**
 * 关于页（系统设置 → 系统 → 关于）：应用标识 + 应用信息 / 设备信息 / 法律信息 + 版权行。
 *
 * <p>只管界面：包名与系统版本是本机启动就能取到的信息，{@link #initView()} 里直接回填，
 * 不留设计稿假值（包名取 {@code getPackageName()}，debug 包带 {@code .debug} 后缀，与正式包不同；
 * 系统版本取 {@code Build.VERSION.RELEASE}）。
 * 剩下三行（版本号、构建号、Kernel Version）先按设计稿写死在布局里，业务要回填时调
 * {@link #bindAppInfo} 与 {@link #bindDeviceInfo} 覆盖即可（版本号取 PackageInfo.versionName、
 * 构建号取 longVersionCode、内核取 System.getProperty("os.version") 加 Build.VERSION.INCREMENTAL）。
 * 法律信息两行：隐私政策进 FragmentPrivacy，开源许可页暂无设计稿，分支留空。
 */
public class FragmentAbout extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentAbout";

    private FragmentAboutBinding binding;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_about, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        initView();
    }

    private void initView() {

        //底部按钮栏：返回键（与物理返回同路，交回 Activity 弹出回退栈）
        binding.btnBack.setOnClickListener(v -> requireActivity().onBackPressed());

        //包名     取安装包真实 applicationId，debug 包会带 .debug 后缀
        binding.tvPackage.setText(requireContext().getPackageName());

        //系统版本     沿用设计稿「Android 空格 + 版本号」的写法，只把号换成真值
        binding.tvAndroid.setText("Android " + Build.VERSION.RELEASE);

        //开源许可：页面未提供设计稿，先占位
        binding.rowOssLicense.setOnClickListener(this);

        //隐私政策
        binding.rowPrivacy.setOnClickListener(this);
    }

    /** 应用信息回填入口：传 null 表示保持布局里的设计稿文案 */
    public void bindAppInfo(String versionName, String buildCode, String packageName) {
        if (binding == null) return;

        if (versionName != null) binding.tvVersionName.setText(versionName);
        if (buildCode != null) binding.tvBuild.setText(buildCode);
        if (packageName != null) binding.tvPackage.setText(packageName);
    }

    /** 设备信息回填入口：同上，null 保持设计稿文案 */
    public void bindDeviceInfo(String androidVersion, String kernelVersion) {
        if (binding == null) return;

        if (androidVersion != null) binding.tvAndroid.setText(androidVersion);
        if (kernelVersion != null) binding.tvKernel.setText(kernelVersion);
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowOssLicense){
            //开源许可页待设计
        } else if (v == binding.rowPrivacy){
            //隐私政策页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentPrivacy(), "FragmentPrivacy")
                    .addToBackStack(null)
                    .commit();
        }
    }

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

}
