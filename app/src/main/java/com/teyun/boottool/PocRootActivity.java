package com.teyun.boottool;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.widget.EditText;
import android.widget.TextView;

/** 创维提权工具页：cmdexecutor / skyrmserver 两条提权通道 + 激活 Shizuku + Shell 终端。 */
public class PocRootActivity extends Activity {

    private TextView tvLog;
    private EditText etCommand;
    private final PocRootManager.Listener logListener = this::appendLog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean useMd3 = getResources().getBoolean(R.bool.md3);
        setContentView(useMd3 ? R.layout.activity_poc_root_material : R.layout.activity_poc_root);

        PocRootManager mgr = PocRootManager.get();
        mgr.init(this);

        tvLog = findViewById(R.id.tvPocLog);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        etCommand = findViewById(R.id.etPocCommand);

        findViewById(R.id.btnPocActivateShizuku).setOnClickListener(v -> mgr.activateShizuku());
        findViewById(R.id.btnPocCmdExec).setOnClickListener(v -> mgr.startCmdexecutorPoc());
        findViewById(R.id.btnPocSkyrm).setOnClickListener(v -> mgr.startSkyrmPoc());
        findViewById(R.id.btnPocSend).setOnClickListener(v -> sendCommand());
        findViewById(R.id.btnPocBack).setOnClickListener(v -> finish());

        Intent svc = new Intent(this, PocRootService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        mgr.addListener(logListener);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        PocRootManager.get().removeListener(logListener);
    }

    private void sendCommand() {
        CharSequence cs = etCommand.getText();
        String cmd = cs == null ? "" : cs.toString();
        PocRootManager.get().sendShellCommand(cmd);
        etCommand.setText("");
    }

    private void appendLog(String line) {
        runOnUiThread(() -> {
            tvLog.append(line + "\n");
            int lines = tvLog.getLineCount();
            if (lines > 0) {
                try {
                    tvLog.scrollTo(0, tvLog.getLayout().getLineBottom(lines - 1));
                } catch (Exception ignored) {
                }
            }
        });
    }
}
