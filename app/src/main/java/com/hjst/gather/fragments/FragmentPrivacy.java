package com.hjst.gather.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentPrivacyBinding;

/**
 * 隐私政策页（关于 → 法律信息 → 隐私政策）：纯展示页，全文按设计稿写在布局里，无点击项。
 *
 * <p>要改文案直接编辑 fragment_privacy.xml 对应 TextView；若日后改成服务端下发，
 * 只需把各节正文换成一个数据列表动态填充，卡片样式（PrivacyCard / PrivacyCardHead /
 * PrivacyBody / PrivacyBullet）已经抽好，照声音页 13 行的写法复用即可。
 */
public class FragmentPrivacy extends Fragment {

    private static final String TAG = "FragmentPrivacy";

    private FragmentPrivacyBinding binding;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_privacy, container, false);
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
        //整页只有静态文案，无交互；返回靠底部导航栏的返回键出回退栈
    }

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

}
