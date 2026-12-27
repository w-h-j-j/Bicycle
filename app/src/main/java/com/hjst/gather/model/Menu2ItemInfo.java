package com.hjst.gather.model;

/**
 * 菜单2 的网格项模型。
 *
 * <p>id 是「顺序记忆」的唯一依据：SharedPreferences 里存的是 id 序列而不是下标，
 * 这样以后增删菜单项时，用户排好的相对顺序仍能被保留（存档里没有的新项按默认顺序接到末尾，
 * 已下架的 id 直接忽略），不会因为多一项少一项而整体错位。
 */
public class Menu2ItemInfo {

    /** 稳定标识，仅用于顺序持久化，不参与显示 */
    private final String id;
    private final int iconRes;
    private final String title;
    /** 右上角红点：标记该项有待处理事项 */
    private final boolean showDot;
    /** 目标 Fragment 全限定类名，业务接跳转时用；界面阶段允许为 null */
    private final String fragmentClassName;

    public Menu2ItemInfo(String id, int iconRes, String title) {
        this(id, iconRes, title, false, null);
    }

    public Menu2ItemInfo(String id, int iconRes, String title, boolean showDot, String fragmentClassName) {
        this.id = id;
        this.iconRes = iconRes;
        this.title = title;
        this.showDot = showDot;
        this.fragmentClassName = fragmentClassName;
    }

    public String getId() {
        return id;
    }

    public int getIconRes() {
        return iconRes;
    }

    public String getTitle() {
        return title;
    }

    public boolean isShowDot() {
        return showDot;
    }

    public String getFragmentClassName() {
        return fragmentClassName;
    }
}
