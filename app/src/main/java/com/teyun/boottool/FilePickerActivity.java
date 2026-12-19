package com.teyun.boottool;

import android.app.Activity;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 自建文件浏览器（设备无系统文件选择器时用）。
 *
 * 用法：
 *  startActivityForResult(new Intent(this, FilePickerActivity.class)
 *      .putExtra("ext", new String[]{".jpg", ".raw"}), REQ);
 *  返回 data.getStringExtra("path") 为选中文件绝对路径。
 *
 * 支持：目录上下导航、按扩展名过滤、显示"上一级"、遥控器焦点高亮。
 */
public class FilePickerActivity extends Activity {

    public static final String EXTRA_EXT = "ext";
    public static final String EXTRA_RESULT_PATH = "path";

    private ListView listView;
    private TextView tvPath;
    private Button btnUp;
    private ArrayAdapter<String> adapter;
    private File currentDir;
    private String[] allowedExt;      // null = 全部
    private final List<File> entries = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("选择文件");

        String[] exts = getIntent().getStringArrayExtra(EXTRA_EXT);
        allowedExt = (exts == null || exts.length == 0) ? null : exts;

        // 纯代码构建 UI，避免依赖布局资源
        listView = new ListView(this);
        tvPath = new TextView(this);
        tvPath.setPadding(16, 16, 16, 8);
        tvPath.setTextSize(14);
        tvPath.setTextColor(0xFF333333);

        btnUp = new Button(this);
        btnUp.setText("↑ 上一级");
        btnUp.setOnClickListener(v -> goUp());

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF5F6F8);
        root.addView(tvPath);
        root.addView(btnUp);
        root.addView(listView, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<String>()) {
            @Override
            public boolean isEnabled(int position) {
                return true;   // 目录也可"选中"（进入）
            }
        };
        listView.setAdapter(adapter);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setOnItemClickListener((parent, view, position, id) -> onItemClick(position));

        File start = pickStartDir();
        enterDir(start);
    }

    private File pickStartDir() {
        // 优先外置存储根目录，其次 /sdcard，再 /storage/emulated/0，最后 /
        File ext = Environment.getExternalStorageDirectory();
        if (ext != null && ext.isDirectory()) return ext;
        File[] candidates = {new File("/sdcard"), new File("/storage/emulated/0"),
                new File("/mnt/usb"), new File("/mnt"), new File("/")};
        for (File f : candidates) if (f.isDirectory()) return f;
        return new File("/");
    }

    private void goUp() {
        if (currentDir == null) return;
        File parent = currentDir.getParentFile();
        enterDir(parent != null ? parent : currentDir);
    }

    private void enterDir(File dir) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) {
            Toast.makeText(this, "无法读取目录: " + dir, Toast.LENGTH_SHORT).show();
            return;
        }
        currentDir = dir;
        tvPath.setText("当前: " + dir.getAbsolutePath());

        File[] files = dir.listFiles();
        entries.clear();
        List<String> labels = new ArrayList<>();

        if (files != null) {
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File f : files) {
                if (f.isDirectory()) {
                    entries.add(f);
                    labels.add("[目录] " + f.getName() + "/");
                } else if (accept(f.getName())) {
                    entries.add(f);
                    labels.add("[文件] " + f.getName() + "  (" + humanSize(f.length()) + ")");
                }
            }
        }
        adapter.clear();
        adapter.addAll(labels);
        adapter.notifyDataSetChanged();
    }

    private boolean accept(String name) {
        if (allowedExt == null) return true;
        String lower = name.toLowerCase();
        for (String e : allowedExt) {
            if (lower.endsWith(e.toLowerCase())) return true;
        }
        return false;
    }

    private void onItemClick(int position) {
        if (position < 0 || position >= entries.size()) return;
        File f = entries.get(position);
        if (f.isDirectory()) {
            enterDir(f);
        } else {
            android.content.Intent data = new android.content.Intent();
            data.putExtra(EXTRA_RESULT_PATH, f.getAbsolutePath());
            setResult(RESULT_OK, data);
            finish();
        }
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + "KB";
        return String.format(java.util.Locale.getDefault(), "%.1fMB", bytes / 1024.0 / 1024.0);
    }

    @Override
    public void onBackPressed() {
        if (currentDir != null && currentDir.getParentFile() != null) {
            goUp();
        } else {
            super.onBackPressed();
        }
    }
}
