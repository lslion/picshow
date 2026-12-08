package com.zuk.picshow.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.zuk.picshow.R;
import com.zuk.picshow.data.Prefs;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 简易目录浏览器：选择照片目录或音乐目录（target=music）。 */
public class DirectoryPickerActivity extends AppCompatActivity {

    private TextView tvPath;
    private DirAdapter adapter;
    private File current;
    private Button btnParent;
    private boolean forMusic;

    private final ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    r -> loadDir());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_dir_picker);

        forMusic = "music".equals(getIntent().getStringExtra("target"));
        setTitle(forMusic ? R.string.pick_music_dir_title : R.string.pick_dir_title);

        tvPath = findViewById(R.id.tv_path);
        btnParent = findViewById(R.id.btn_parent);
        RecyclerView rv = findViewById(R.id.rv_dirs);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new DirAdapter();
        rv.setAdapter(adapter);

        btnParent.setOnClickListener(v -> {
            File parent = current == null ? null : current.getParentFile();
            if (parent != null && parent.canRead() && !isTopRoot(parent)) {
                current = parent;
                loadDir();
            }
        });

        findViewById(R.id.btn_use).setOnClickListener(v -> {
            if (current != null) {
                if (forMusic) {
                    Prefs.get(this).setMusicDir(current.getAbsolutePath());
                    Toast.makeText(this, R.string.music_dir_selected, Toast.LENGTH_SHORT).show();
                } else {
                    Prefs.get(this).setPhotoDir(current.getAbsolutePath());
                    Toast.makeText(this, R.string.dir_selected, Toast.LENGTH_SHORT).show();
                }
                setResult(RESULT_OK);
                finish();
            }
        });

        String last = forMusic ? Prefs.get(this).musicDir() : Prefs.get(this).photoDir();
        if (!last.isEmpty() && new File(last).isDirectory()) {
            current = new File(last);
        } else {
            current = Environment.getExternalStorageDirectory();
        }
    }

    private boolean isTopRoot(File f) {
        try {
            return f.getCanonicalPath().equals(
                    Environment.getExternalStorageDirectory().getCanonicalPath());
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ensurePermission();
        loadDir();
    }

    private void ensurePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (!Environment.isExternalStorageManager()) {
                new AlertDialog.Builder(this)
                        .setMessage(R.string.dir_need_permission)
                        .setPositiveButton(R.string.ok, (d, w) -> {
                            try {
                                startActivity(new Intent(
                                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        android.net.Uri.parse("package:" + getPackageName())));
                            } catch (Exception ignored) {
                            }
                        })
                        .setNegativeButton(R.string.cancel, null)
                        .show();
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            permLauncher.launch(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE});
        }
    }

    private void loadDir() {
        if (current == null) return;
        tvPath.setText(getString(R.string.pick_dir_current, current.getAbsolutePath()));
        btnParent.setEnabled(current.getParentFile() != null && !isTopRoot(current));

        List<File> dirs = new ArrayList<>();
        File[] files = current.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory() && !f.isHidden() && !f.getName().startsWith(".")) {
                    dirs.add(f);
                }
            }
            Collections.sort(dirs);
        }
        adapter.setData(dirs);
    }

    private static class DirItem {
        final File file;

        DirItem(File file) {
            this.file = file;
        }
    }

    private class DirAdapter extends RecyclerView.Adapter<VH> {
        private final List<File> data = new ArrayList<>();

        void setData(List<File> list) {
            data.clear();
            data.addAll(list);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_text, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int position) {
            final File f = data.get(position);
            h.tvTitle.setText(f.getName());
            int sub = countDirs(f);
            h.tvSub.setVisibility(sub > 0 ? View.VISIBLE : View.GONE);
            h.tvSub.setText(sub + " 个子目录");
            h.itemView.setOnClickListener(v -> {
                current = f;
                loadDir();
            });
        }

        private int countDirs(File dir) {
            File[] arr = dir.listFiles();
            int n = 0;
            if (arr != null) {
                for (File f : arr) {
                    if (f.isDirectory() && !f.isHidden()) n++;
                }
            }
            return n;
        }

        @Override
        public int getItemCount() {
            return data.size();
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        TextView tvTitle, tvSub;

        VH(@NonNull View itemView) {
            super(itemView);
            tvTitle = itemView.findViewById(R.id.tv_title);
            tvSub = itemView.findViewById(R.id.tv_subtitle);
        }
    }
}
