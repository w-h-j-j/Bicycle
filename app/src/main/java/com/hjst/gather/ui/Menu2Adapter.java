package com.hjst.gather.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.hjst.gather.R;
import com.hjst.gather.model.Menu2ItemInfo;

import java.util.List;

/**
 * 菜单2 网格适配器：负责显示、拖动换位与「抖动」编辑态动画。
 *
 * <p>抖动用的是 itemView 的 ROTATION 属性动画（REVERSE + INFINITE），每项再随机一个
 * 0~120ms 的 startDelay 错开相位 —— 全部同相摆动看起来像整块屏幕在闪，随机相位才有
 * iOS 主屏编辑那种各自微晃的感觉。动画一律挂在 Holder 上，随 onViewRecycled 取消，
 * 否则 ObjectAnimator 会持有已回收的 itemView（间接持有整棵视图树与 Activity）。
 *
 * <p>拖动本身由外部 ItemTouchHelper 驱动，这里只提供 {@link #onItemMove} 做数据换位，
 * 并靠 {@link #setEditing} 决定「点击是否失效 + 是否抖动」。
 */
public class Menu2Adapter extends RecyclerView.Adapter<Menu2Adapter.Holder> {

    /** 抖动幅度：设计稿要求「轻微」，超过 2° 就会显得在跳而不是在抖 */
    private static final float JIGGLE_DEGREES = 1.4f;
    /** 单程时长：与 iOS 主屏编辑的摆动节奏接近 */
    private static final long JIGGLE_HALF_PERIOD_MS = 140L;
    /** 随机相位上限，避免整屏同相 */
    private static final int JIGGLE_MAX_START_DELAY_MS = 120;

    public interface OnItemClickListener {
        void onItemClick(Menu2ItemInfo item, int position);
    }

    /**
     * 长按回调。把 Holder 一起抛出去，外部才能拿它调 {@code ItemTouchHelper.startDrag(holder)}
     * —— 长按是「先切编辑态、再顺手把这一项抓起来」，顺序反了 ItemTouchHelper 会抓空。
     */
    public interface OnItemLongClickListener {
        void onItemLongClick(Holder holder, int position);
    }

    private final List<Menu2ItemInfo> itemList;
    private OnItemClickListener clickListener;
    private OnItemLongClickListener longClickListener;
    /** 是否处于拖动（编辑）模式 */
    private boolean editing;

    public Menu2Adapter(List<Menu2ItemInfo> itemList) {
        this.itemList = itemList;
    }

    public void setOnItemClickListener(OnItemClickListener listener) {
        this.clickListener = listener;
    }

    public void setOnItemLongClickListener(OnItemLongClickListener listener) {
        this.longClickListener = listener;
    }

    public void setEditing(boolean editing) {
        this.editing = editing;
    }

    public boolean isEditing() {
        return editing;
    }

    /**
     * 按当前编辑态起/停所有「已附着」项的抖动。
     *
     * <p>只遍历 RecyclerView 当前 child，不用 notifyDataSetChanged —— 拖动过程中刷新整屏会打断
     * ItemTouchHelper 的手势跟踪。滚动进来才绑定的项由 {@link #onBindViewHolder} 补上。
     *
     * @param rv 已绑定本 adapter 的列表
     */
    public void refreshJiggle(RecyclerView rv) {
        if (rv == null) return;
        for (int i = 0; i < rv.getChildCount(); i++) {
            RecyclerView.ViewHolder vh = rv.getChildViewHolder(rv.getChildAt(i));
            if (vh instanceof Holder) {
                ((Holder) vh).setJiggle(editing);
            }
        }
    }

    /**
     * 拖动换位：数据先换、再通知列表。
     * ItemTouchHelper 会逐格回调过来，所以这里只做相邻交换，不做整段移动。
     */
    public void onItemMove(int fromPos, int toPos) {
        if (fromPos < 0 || toPos < 0 || fromPos >= itemList.size() || toPos >= itemList.size()
                || fromPos == toPos) {
            return;
        }
        Menu2ItemInfo moving = itemList.remove(fromPos);
        itemList.add(toPos, moving);
        notifyItemMoved(fromPos, toPos);
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_menu2, parent, false);
        final Holder holder = new Holder(view);
        // 监听只在创建时注册一次，位置一律用 getBindingAdapterPosition() 现取，
        // 避免拖动换位后闭包里的旧 position 指到别的项
        view.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int pos = holder.getBindingAdapterPosition();
                if (editing || pos == RecyclerView.NO_POSITION || clickListener == null) {
                    // 编辑态下点击不跳转：这时候手指是拿来排顺序的
                    return;
                }
                clickListener.onItemClick(itemList.get(pos), pos);
            }
        });
        view.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                int pos = holder.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION || longClickListener == null) {
                    return false;
                }
                longClickListener.onItemLongClick(holder, pos);
                // 返回 true 表示长按已被消费，否则列表还会吃到后续的滑动/点击序列
                return true;
            }
        });
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        Menu2ItemInfo item = itemList.get(position);

        holder.ivIcon.setImageResource(item.getIconRes());
        holder.tvTitle.setText(item.getTitle());
        holder.viewDot.setVisibility(item.isShowDot() ? View.VISIBLE : View.GONE);
        // 复用而来的 Holder 可能还带着上一次（或别的项）的动画与旋转，必须在这里归位
        holder.setJiggle(editing);
    }

    @Override
    public void onViewRecycled(@NonNull Holder holder) {
        super.onViewRecycled(holder);
        holder.stopJiggle();
    }

    /**
     * 回屏即按当前编辑态校正抖动。
     *
     * <p>抖动只挂「绑定 + 遍历当前 children」是不够的：离屏缓存（mCachedViews）和预取来的
     * Holder 回屏时不走 {@code onBindViewHolder}，而进/退编辑态那一刻它们又还不在 children 里，
     * 于是两头都漏——表现为「滑到底部有的项不抖」和「退出编辑态仍有项在抖」。
     * attach/detach 才是 View 真正的可见性边界，必须在这儿补一刀。</p>
     */
    @Override
    public void onViewAttachedToWindow(@NonNull Holder holder) {
        super.onViewAttachedToWindow(holder);
        holder.setJiggle(editing);
    }

    /** 离屏立即停：屏外没人在看，留着动画既白跑，又会把抖动状态带进下一次回屏 */
    @Override
    public void onViewDetachedFromWindow(@NonNull Holder holder) {
        super.onViewDetachedFromWindow(holder);
        holder.stopJiggle();
    }

    @Override
    public int getItemCount() {
        return itemList == null ? 0 : itemList.size();
    }

    public static class Holder extends RecyclerView.ViewHolder {

        final ImageView ivIcon;
        final TextView tvTitle;
        final View viewDot;
        /** 本项的抖动动画，null 表示当前没挂动画 */
        private ObjectAnimator jiggle;
        /** 本项「应当正在抖」的状态位：起停的唯一依据 */
        private boolean jiggleOn;

        public Holder(@NonNull View itemView) {
            super(itemView);
            ivIcon = itemView.findViewById(R.id.iv_menu2_icon);
            tvTitle = itemView.findViewById(R.id.tv_menu2_title);
            viewDot = itemView.findViewById(R.id.view_menu2_dot);
        }

        /**
         * 开启/停止本项抖动。
         *
         * <p>幂等判据用自维护的 {@code jiggleOn}，两个看着更"聪明"的写法都有坑：
         * <ul>
         *   <li>{@code jiggle != null}：字段可能还指着已被系统 cancel 掉的动画，把新动画挡死，
         *       这一项就再也不抖；</li>
         *   <li>{@code jiggle.isRunning()}：带 startDelay 的动画在延迟到期前 isRunning() 恒为 false
         *       （AOSP ValueAnimator 的 mRunning 要到 doAnimationFrame 里延迟走完才置 true），
         *       而这里正是用随机 startDelay 打散相位，于是 bind、attach 连着调就会重建动画、
         *       顺带把相位和延迟重置一遍。</li>
         * </ul>
         * 起停全部收敛到本方法与 {@link #stopJiggle}，状态位不会和真实意图脱节。</p>
         *
         * @param on true = 处于编辑态，需要摆动
         */
        public void setJiggle(boolean on) {
            if (!on) {
                stopJiggle();
                return;
            }
            if (jiggleOn) {
                return;                       // 已在抖：别叠动画、别重置相位
            }
            jiggleOn = true;
            jiggle = ObjectAnimator.ofFloat(itemView, View.ROTATION, -JIGGLE_DEGREES, JIGGLE_DEGREES);
            jiggle.setDuration(JIGGLE_HALF_PERIOD_MS);
            jiggle.setRepeatCount(ValueAnimator.INFINITE);
            jiggle.setRepeatMode(ValueAnimator.REVERSE);
            jiggle.setStartDelay((long) (Math.random() * JIGGLE_MAX_START_DELAY_MS));
            jiggle.start();
        }

        /** 停动画并把角度归零：不清 rotation 的话项会停在半偏状态，看着像排版歪了 */
        public void stopJiggle() {
            jiggleOn = false;
            if (jiggle != null) {
                jiggle.cancel();
                jiggle = null;
            }
            itemView.setRotation(0f);
        }
    }
}
