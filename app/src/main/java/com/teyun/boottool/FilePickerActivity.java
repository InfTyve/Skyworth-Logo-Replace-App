package com.teyun.boottool;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 自建文件浏览器（设备无系统文件选择器时用）。
 *
 * 目录读取走 root shell（PrivilegeManager），规避 TV 上普通 App 进程
 * 因 SELinux 无法读 /storage/emulated/0、U盘 等目录的问题。
 *
 * 用法：
 *  startActivityForResult(new Intent(this, FilePickerActivity.class)
 *      .putExtra("ext", new String[]{".jpg", ".raw"}), REQ);
 *  返回 data.getStringExtra("path") 为选中文件绝对路径。
 */
public class FilePickerActivity extends Activity {

    public static final String EXTRA_EXT = "ext";
    public static final String EXTRA_RESULT_PATH = "path";

    private ListView listView;
    private TextView tvPath;
    private PrivilegeManager priv;
    private ArrayAdapter<String> adapter;
    private String currentDir;
    private String[] allowedExt;
    private final List<String> entries = new ArrayList<>();     // 绝对路径
    private final List<Boolean> dirFlags = new ArrayList<>();   // 是否目录

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.file_picker_title);

        String[] exts = getIntent().getStringArrayExtra(EXTRA_EXT);
        allowedExt = (exts == null || exts.length == 0) ? null : exts;
        priv = new PrivilegeManager(this);   // 复用 MainActivity 已检测的授权状态

        listView = new ListView(this);
        tvPath = new TextView(this);
        tvPath.setPadding(16, 16, 16, 8);
        tvPath.setTextSize(14);
        tvPath.setTextColor(0xFF333333);

        Button btnUp = new Button(this);
        btnUp.setText(R.string.btn_up);
        btnUp.setOnClickListener(v -> goUp());

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF5F6F8);
        root.addView(tvPath);
        root.addView(btnUp);
        root.addView(listView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());
        listView.setAdapter(adapter);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setOnItemClickListener((parent, view, position, id) -> onItemClick(position));

        enterDir(findStartDir());
    }

    /** 探测一个可读的起始目录：内置存储 / U盘 优先。 */
    private String findStartDir() {
        String[] candidates = {
                "/storage/emulated/0", "/sdcard", "/mnt/usb", "/mnt",
                "/storage", "/"
        };
        for (String d : candidates) {
            PrivilegeManager.ExecResult r = priv.exec("ls -1 '" + d + "' >/dev/null 2>&1 && echo OK");
            if (r.success && r.output.contains("OK")) return d;
        }
        return "/";
    }

    private void goUp() {
        if (currentDir == null) return;
        int i = currentDir.lastIndexOf('/');
        String parent = i <= 0 ? "/" : currentDir.substring(0, i);
        enterDir(parent.equals(currentDir) ? "/" : parent);
    }

    /** 用 root shell 列目录。ls -1F：目录带 / 后缀，可执行文件带 *，链接带 @。 */
    private void enterDir(final String dir) {
        new Thread(() -> {
            final PrivilegeManager.ExecResult r = priv.exec(
                    "ls -1F '" + dir + "' 2>&1");
            runOnUiThread(() -> {
                if (!r.success || r.output.contains("No such file") || r.output.contains("Permission denied")) {
                    Toast.makeText(this, getString(R.string.toast_dir_read_failed, dir), Toast.LENGTH_SHORT).show();
                    return;
                }
                currentDir = dir;
                tvPath.setText(getString(R.string.path_current, dir));

                entries.clear();
                dirFlags.clear();
                List<String> names = new ArrayList<>();
                String[] lines = r.output.split("\\n");
                for (String line : lines) {
                    if (line == null || line.isEmpty()) continue;
                    boolean isDir = line.endsWith("/");
                    String name = line;
                    if (isDir || line.endsWith("*") || line.endsWith("@")) {
                        name = line.substring(0, line.length() - 1);
                    }
                    if (isDir) {
                        entries.add(join(dir, name));
                        dirFlags.add(true);
                        names.add(getString(R.string.entry_dir_format, name));
                    } else if (accept(name)) {
                        entries.add(join(dir, name));
                        dirFlags.add(false);
                        names.add(getString(R.string.entry_file_format, name));
                    }
                }
                // 目录在前、文件在后，各自按名称排序
                List<Integer> idx = new ArrayList<>();
                for (int i = 0; i < names.size(); i++) idx.add(i);
                idx.sort(new Comparator<Integer>() {
                    @Override
                    public int compare(Integer a, Integer b) {
                        boolean da = dirFlags.get(a), db = dirFlags.get(b);
                        if (da != db) return da ? -1 : 1;
                        return names.get(a).compareToIgnoreCase(names.get(b));
                    }
                });
                List<String> sortedLabels = new ArrayList<>();
                List<String> sortedEntries = new ArrayList<>();
                List<Boolean> sortedDirs = new ArrayList<>();
                for (int i : idx) {
                    sortedLabels.add(names.get(i));
                    sortedEntries.add(entries.get(i));
                    sortedDirs.add(dirFlags.get(i));
                }
                entries.clear(); entries.addAll(sortedEntries);
                dirFlags.clear(); dirFlags.addAll(sortedDirs);
                adapter.clear();
                adapter.addAll(sortedLabels);
                adapter.notifyDataSetChanged();
            });
        }, "picker-list").start();
    }

    private String join(String dir, String name) {
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    private boolean accept(String name) {
        if (allowedExt == null) return true;
        String lower = name.toLowerCase();
        for (String e : allowedExt) if (lower.endsWith(e.toLowerCase())) return true;
        return false;
    }

    private void onItemClick(int position) {
        if (position < 0 || position >= entries.size()) return;
        String path = entries.get(position);
        if (dirFlags.get(position)) {
            enterDir(path);
        } else {
            Intent data = new Intent();
            data.putExtra(EXTRA_RESULT_PATH, path);
            setResult(RESULT_OK, data);
            finish();
        }
    }

    @Override
    public void onBackPressed() {
        if (currentDir != null && !"/".equals(currentDir)) {
            goUp();
        } else {
            super.onBackPressed();
        }
    }
}
