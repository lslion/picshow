package com.zuk.picshow.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.switchmaterial.SwitchMaterial;
import com.zuk.picshow.R;
import com.zuk.picshow.model.ScheduleItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 定时时间段列表。 */
public class ScheduleAdapter extends RecyclerView.Adapter<ScheduleAdapter.VH> {

    public interface Listener {
        void onToggle(ScheduleItem item, boolean enabled);

        void onOpen(ScheduleItem item);
    }

    private final List<ScheduleItem> items = new ArrayList<>();
    private final Listener listener;
    private final String[] dayNames;

    public ScheduleAdapter(Listener listener) {
        this.listener = listener;
        // bit0=周一 ... bit6=周日
        dayNames = new String[]{
                "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
    }

    public void setItems(List<ScheduleItem> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_schedule, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        final ScheduleItem s = items.get(position);
        h.tvTime.setText(String.format(Locale.US, "%02d:%02d - %02d:%02d",
                s.startMin / 60, s.startMin % 60, s.endMin / 60, s.endMin % 60));
        h.tvDays.setText(daysText(s));
        h.sw.setOnCheckedChangeListener(null);
        h.sw.setChecked(s.enabled);
        h.sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (listener != null) listener.onToggle(s, isChecked);
        });
        h.itemView.setOnClickListener(v -> {
            if (listener != null) listener.onOpen(s);
        });
    }

    private String daysText(ScheduleItem s) {
        if (s.daysMask == 0) return "未选择";
        if (s.daysMask == 0x7F) return "每天";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if ((s.daysMask & (1 << i)) != 0) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(dayNames[i]);
            }
        }
        return sb.toString();
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        TextView tvTime, tvDays;
        SwitchMaterial sw;

        VH(@NonNull View itemView) {
            super(itemView);
            tvTime = itemView.findViewById(R.id.tv_time);
            tvDays = itemView.findViewById(R.id.tv_days);
            sw = itemView.findViewById(R.id.sw_enabled);
        }
    }
}
