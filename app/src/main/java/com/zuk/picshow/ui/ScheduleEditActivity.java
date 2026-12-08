package com.zuk.picshow.ui;

import android.app.TimePickerDialog;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.switchmaterial.SwitchMaterial;
import com.zuk.picshow.R;
import com.zuk.picshow.data.Prefs;
import com.zuk.picshow.model.ScheduleItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 编辑一条定时时间段（支持跨夜）。 */
public class ScheduleEditActivity extends AppCompatActivity {

    private static final String[] DAY_KEYS = {
            "day_mon", "day_tue", "day_wed", "day_thu", "day_fri", "day_sat", "day_sun"};

    private Prefs prefs;
    private ScheduleItem item;
    private boolean isNew = false;

    private SwitchMaterial swEnabled;
    private TextView tvStart, tvEnd;
    private final LinearLayout[] dayViews = new LinearLayout[7];
    private final TextView[] dayLabels = new TextView[7];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_schedule_edit);
        prefs = Prefs.get(this);

        int id = getIntent().getIntExtra("id", -1);
        if (id == -1) {
            isNew = true;
            item = new ScheduleItem((int) (System.currentTimeMillis() / 1000L),
                    true, 0x7F, 8 * 60, 22 * 60);
        } else {
            item = null;
            for (ScheduleItem s : prefs.schedules()) {
                if (s.id == id) {
                    item = s;
                    break;
                }
            }
            if (item == null) {
                finish();
                return;
            }
        }

        swEnabled = findViewById(R.id.sw_enabled);
        tvStart = findViewById(R.id.tv_start);
        tvEnd = findViewById(R.id.tv_end);
        LinearLayout rowDays = findViewById(R.id.row_days);

        swEnabled.setChecked(item.enabled);

        buildDayChips(rowDays);
        refreshTimes();

        findViewById(R.id.btn_start).setOnClickListener(v -> pickTime(true));
        findViewById(R.id.btn_end).setOnClickListener(v -> pickTime(false));

        Button btnDelete = findViewById(R.id.btn_delete);
        btnDelete.setVisibility(isNew ? View.GONE : View.VISIBLE);
        btnDelete.setOnClickListener(v -> {
            deleteCurrent();
            finish();
        });

        findViewById(R.id.btn_save).setOnClickListener(v -> save());
    }

    private void buildDayChips(LinearLayout row) {
        int dp8 = (int) (8 * getResources().getDisplayMetrics().density);
        for (int i = 0; i < 7; i++) {
            final int idx = i;
            LinearLayout holder = new LinearLayout(this);
            holder.setBackgroundResource(R.drawable.bg_chip);
            holder.setPadding(dp8, dp8 / 2, dp8, dp8 / 2);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp8 / 2, 0, dp8 / 2, 0);
            holder.setLayoutParams(lp);
            holder.setGravity(Gravity.CENTER);

            TextView label = new TextView(this);
            int resId = getResources().getIdentifier(DAY_KEYS[i], "string", getPackageName());
            label.setText(resId != 0 ? getString(resId) : DAY_KEYS[i]);
            label.setTextColor(0xFF333333);
            holder.addView(label);

            holder.setOnClickListener(v -> {
                item.daysMask ^= (1 << idx);
                refreshDayChips();
            });

            row.addView(holder);
            dayViews[i] = holder;
            dayLabels[i] = label;
        }
        refreshDayChips();
    }

    private void refreshDayChips() {
        for (int i = 0; i < 7; i++) {
            boolean selected = (item.daysMask & (1 << i)) != 0;
            dayViews[i].setBackgroundResource(
                    selected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            dayLabels[i].setTextColor(selected ? 0xFFFFFFFF : 0xFF333333);
        }
    }

    private void refreshTimes() {
        tvStart.setText(String.format(Locale.US, "%02d:%02d", item.startMin / 60, item.startMin % 60));
        tvEnd.setText(String.format(Locale.US, "%02d:%02d", item.endMin / 60, item.endMin % 60));
    }

    private void pickTime(final boolean isStart) {
        int cur = isStart ? item.startMin : item.endMin;
        TimePickerDialog dlg = new TimePickerDialog(this, (view, hourOfDay, minute) -> {
            int v = hourOfDay * 60 + minute;
            if (isStart) item.startMin = v;
            else item.endMin = v;
            refreshTimes();
        }, cur / 60, cur % 60, true);
        dlg.show();
    }

    private void save() {
        if (item.daysMask == 0) {
            Toast.makeText(this, R.string.schedule_need_days, Toast.LENGTH_SHORT).show();
            return;
        }
        if (item.startMin == item.endMin) {
            Toast.makeText(this, R.string.schedule_time_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        item.enabled = swEnabled.isChecked();
        List<ScheduleItem> list = new ArrayList<>(prefs.schedules());
        if (isNew) {
            list.add(item);
        } else {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id == item.id) {
                    list.set(i, item);
                    break;
                }
            }
        }
        prefs.saveSchedules(list);
        Toast.makeText(this, R.string.schedule_saved, Toast.LENGTH_SHORT).show();
        finish();
    }

    private void deleteCurrent() {
        List<ScheduleItem> list = new ArrayList<>(prefs.schedules());
        List<ScheduleItem> out = new ArrayList<>();
        for (ScheduleItem s : list) {
            if (s.id != item.id) out.add(s);
        }
        prefs.saveSchedules(out);
    }
}
