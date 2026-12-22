package com.qianxian.adbmanager;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class MainActivity extends Activity {

    private static final String TAG = "AdbManager";

    
    /** Toast 提示总开关：false = 关闭全部 Toast（仅写日志），true = 恢复提示 */
    private static final boolean TOAST_ENABLED = false;

    private TextView tvStatus;
    private TextView tvVersion;
    private Switch swAdb;
    private TextView tvUsbDetail;
    private Button btnRevokeUsbAuth;
    private Button btnExit;
    private View statusIndicator;

    private TextView tvWirelessStatus;
    private TextView tvIpPort;
    private Switch swWireless;
    private Switch swAutoRestore;
    private TextView tvWifiClients;

    private Button btnGenPair;
    private Button btnPairQr;
    private android.app.Dialog pairingDialog;
    private android.widget.ImageView dialogPairQr;
    private TextView dialogPairCode;
    private TextView dialogPairPort;
    private TextView dialogCountdown;
    private final android.os.Handler dialogHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable dialogCountdownRunnable;
    private Runnable pairingCleanupRunnable;
    private boolean pairingWithQr;
    private android.widget.LinearLayout llPairedDevices;
    private TextView tvPairedEmpty;

    private WirelessPairingHelper pairingHelper;

        private final android.os.Handler usbPollHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        private Runnable usbPollRunnable;

        private String currentPairCode = "";
    /** 最近一次配对成功的客户端 IP，用于把系统给出的客户端名称标到同一行。 */
    private String lastConnectedClientIp = "";

    /** 防止程序化 setChecked 触发 OnCheckedChangeListener */
    private boolean suppressSwitch = false;

    /**
     * USB 调试切换进行中。
     * 期间 2 秒轮询（updateStatus）不再回写开关，等真实状态确认后由切换流程一次性落定，
     * 否则会出现「先切过去、被校正回来、再被轮询掰一次」的来回弹。
     */
    private boolean adbSwitchBusy = false;

    /** 等底层 USB 调试真正生效的轮次（每轮 300ms，约 5 秒）。 */
    private static final int ADB_SETTLE_ROUNDS = 16;

    /** 切换失败时顶栏文案的保留时长：Toast 默认关闭，失败原因得在界面上停留一会儿才看得见。 */
    private static final long USB_FAIL_HINT_MS = 5000L;

    /** 最近一次切换失败的提示；在 usbAdbFailUntilMs 之前优先于常规状态显示。 */
    private String usbAdbFailMsg = "";
    private long usbAdbFailUntilMs = 0L;

    /** 统一出口：关闭 Toast 时只写日志，保留原文便于排查。 */
    private void toast(String msg) {
        toast(msg, false);
    }

    private void toast(String msg, boolean longDuration) {
        Log.i(TAG, "Toast: " + msg);
        if (!TOAST_ENABLED) return;
        Toast.makeText(this, msg, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        
        
        
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_VISIBLE);

        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tv_status);
        tvVersion = findViewById(R.id.tv_version);
        swAdb = findViewById(R.id.sw_adb);
        tvUsbDetail = findViewById(R.id.tv_usb_detail);
        btnRevokeUsbAuth = findViewById(R.id.btn_revoke_usb_auth);
        btnExit = findViewById(R.id.btn_exit);
        statusIndicator = findViewById(R.id.status_indicator);

        tvWirelessStatus = findViewById(R.id.tv_wireless_status);
        tvIpPort = findViewById(R.id.tv_ip_port);
        swWireless = findViewById(R.id.sw_wireless);
        swAutoRestore = findViewById(R.id.sw_auto_restore);
        tvWifiClients = findViewById(R.id.tv_wifi_clients);

        btnGenPair = findViewById(R.id.btn_gen_pair);
        btnPairQr = findViewById(R.id.btn_pair_qr);
        llPairedDevices = findViewById(R.id.ll_paired_devices);
        tvPairedEmpty = findViewById(R.id.tv_paired_empty);

        tvVersion.setText("v" + appVersionName());

        grantAllRuntimePermissions();
        updateStatus();
        updateWirelessStatus();
        updateConnectionStatus();

        pairingHelper = new WirelessPairingHelper(this);

        swAdb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressSwitch) return;
            Log.i(TAG, "========== ADB切换: " + (isChecked ? "开启" : "关闭") + " ==========");
            applyUsbAdbSwitch(isChecked);
        });
        swWireless.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressSwitch) return;
            // USB 与无线是同一个 adbd 上的两个独立 transport：切无线走热切换（只改
            // adb_wifi_enabled，adbd 自己起/停 TLS 监听），不杀进程，因此不会牵连有线 USB 调试，
            // 也就不需要「会断开有线连接」的二次确认。只有极少数 ROM 热切换不生效才会重启兜底。
            // 下发失败（端口没切过来）时回退到拨动前的状态，避免开关停在假状态上。
            applyWirelessAdb(isChecked, !isChecked);
        });

        // 自动恢复总开关：关闭后后台不再自动拉起/修复无线 ADB，开机也不会反复弹授权窗。
        suppressSwitch = true;
        swAutoRestore.setChecked(AdbCtl.isAutoRestoreEnabled(this));
        suppressSwitch = false;
        swAutoRestore.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressSwitch) return;
            // 关闭时一并清掉“希望开启”的意愿：避免后台仍记着要恢复，条件满足时又被拉起。
            AdbCtl.setAutoRestoreEnabled(this, isChecked);
            if (!isChecked) AdbCtl.setWirelessDesired(this, false);
            toast(isChecked ? getString(R.string.auto_restore_on) : getString(R.string.auto_restore_off));
        });

        btnRevokeUsbAuth.setOnClickListener(v -> confirmRevokeUsbAuth());

        btnGenPair.setOnClickListener(v -> showPairingDialog(false));

        btnPairQr.setOnClickListener(v -> showPairingDialog(true));

        renderPairedDevices();

        btnExit.setOnClickListener(v -> {
            Log.i(TAG, "========== 点击退出 ==========");
            finish();
        });

        try {
            // Android 12+ 起后台/前台切换受限，统一用 startForegroundService 拉保活服务
            // Android 12+ 起后台不能裸 startService，统一走前台启动
            startForegroundService(new Intent(this, AdbService.class));
            Log.i(TAG, "已启动 AdbService(保活/状态监听)");
        } catch (Exception e) {
            Log.e(TAG, "启动 AdbService 失败", e);
        }
    }

    
    /** 当前包的版本名（与 AndroidManifest 的 versionName 一致），读取失败时占位。 */
    private String appVersionName() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName != null ? info.versionName : "-";
        } catch (Exception e) {
            Log.w(TAG, "读取版本号失败", e);
            return "-";
        }
    }

    /**
     * 有线 USB 调试的唯一下发出口：设置项 + 底层（composition / adbd / 必要的控制器角色）。
     * 手动开关与冷启动默认策略都走这里，避免「设置里显示关闭、底层 adbd 还在跑」的假关闭。
     *
     * @return null 表示成功；否则为失败原因
     */
    private String applyAdbState(boolean enabled) {
        return AdbCtl.setUsbAdb(this, enabled);
    }

    private void grantAllRuntimePermissions() {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo info = pm.getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
            if (info.requestedPermissions != null) {
                UserHandle userHandle = Process.myUserHandle();
                java.lang.reflect.Method m = PackageManager.class.getMethod("grantRuntimePermission", String.class, String.class, UserHandle.class);
                for (String perm : info.requestedPermissions) {
                    try {
                        m.invoke(pm, getPackageName(), perm, userHandle);
                        Log.i(TAG, "已授予权限: " + perm);
                    } catch (Exception e) {
                        Log.w(TAG, "授予权限失败: " + perm);
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "grantAllRuntimePermissions 失败", e);
        }
    }

    private void setSwitchChecked(Switch sw, boolean checked) {
        if (sw.isChecked() == checked) return;
        suppressSwitch = true;
        sw.setChecked(checked);
        suppressSwitch = false;
    }

    private String execReadLine(String... cmd) {
        try {
            java.lang.Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = br.readLine();
            p.waitFor();
            return line != null ? line.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 当前连在 adbd 上的无线客户端 IP。
     *
     * 解析统一走 `AdbCtl.activeClients()`（netstat 不可用时回退 `/proc/net/tcp`），
     * 界面与后台修复判定共用一套结果，避免两处各判一次结果漂移。
     */
    private java.util.List<String> getWirelessClients() {
        return AdbCtl.activeClients();
    }

    /** 无线客户端检测 */
    private void updateConnectionStatus() {
        new Thread(() -> {
            java.util.List<String> clients = getWirelessClients();
            String label = AdbCtl.lastClientLabel();

            final String wifiText;
            final int wifiColor;
            if (clients.isEmpty()) {
                wifiText = getString(R.string.wifi_clients_none);
                wifiColor = Color.parseColor("#888888");
            } else {
                java.util.List<String> shown = new java.util.ArrayList<>(clients);
                if (!label.isEmpty()) {
                    int idx = clients.size() == 1 ? 0 : clients.indexOf(lastConnectedClientIp);
                    if (idx < 0) idx = 0;
                    shown.set(idx, shown.get(idx) + " (" + label + ")");
                }
                String joined = android.text.TextUtils.join(", ", shown);
                wifiText = clients.size() == 1 && !label.isEmpty()
                        ? getString(R.string.wifi_clients_one, joined)
                        : getString(R.string.wifi_clients_many, joined, clients.size());
                wifiColor = Color.parseColor("#27AE60");
            }

            runOnUiThread(() -> {
                tvWifiClients.setText(wifiText);
                tvWifiClients.setTextColor(wifiColor);
            });
        }).start();
    }

    /**
     * USB 调试开关：不再「先切 UI 再校正」，而是**拿到真实状态后才切**。
     *
     * 拨动后开关会被系统切成新状态，这里先拨回拨动前的状态并置灰、文案显示「开启中/关闭中」，
     * 等底层状态确认后再由 {@link #updateStatus()} 一次性落到真实状态：
     * - 成功 → 只切一次，切到目标状态；
     * - 失败 → 真实状态仍是拨动前的状态，开关原地不动，只提示失败。
     * 期间置 adbSwitchBusy，2 秒轮询不会再把开关掰回去。
     */
    private void applyUsbAdbSwitch(boolean target) {
        if (adbSwitchBusy) return;
        adbSwitchBusy = true;

        // 开关先回到拨动前的状态：真实状态没确认前不假装已经生效
        setSwitchChecked(swAdb, !target);
        swAdb.setEnabled(false);
        tvStatus.setText(getString(target ? R.string.status_adb_turning_on : R.string.status_adb_turning_off));
        tvStatus.setTextColor(Color.parseColor("#888888"));
        statusIndicator.setBackgroundColor(Color.parseColor("#888888"));

        new Thread(() -> {
            final String err = setAdbEnabled(target);
            // 成败只看底层真实状态（adbd 在跑 且 composition 真的带上/摘掉 adb）。
            // 不能只看我们写入的设置项——设置项几乎必然写成功，那样「成功」判定就永远为真。
            final boolean ok = waitForUsbAdbActive(target);
            Log.i(TAG, "ADB切换结果: 目标=" + (target ? "开" : "关") + " 成功=" + ok
                    + " 告警=" + err);

            runOnUiThread(() -> {
                // 先解除 busy，让 updateStatus() 把开关落到真实状态
                adbSwitchBusy = false;
                swAdb.setEnabled(true);
                updateStatus();

                // 动过 adbd 就可能换了无线端口、作废了配对码：一并刷新，别让界面停在旧值
                if (ok && !target) {
                    updateWirelessStatus();
                    markPairCodeStale();
                }

                if (!ok) {
                    // 底层没切过去就拨回拨动前的状态，别让开关停在假状态上
                    setSwitchChecked(swAdb, !target);
                    String msg = "ADB " + getString(target ? R.string.adb_switch_fail : R.string.adb_switch_off_fail)
                            + (err != null ? "(" + err.trim() + ")" : "");
                    usbAdbFailMsg = msg;
                    usbAdbFailUntilMs = System.currentTimeMillis() + USB_FAIL_HINT_MS;
                    tvStatus.setText(msg);
                    tvStatus.setTextColor(Color.parseColor("#E74C3C"));
                    statusIndicator.setBackgroundColor(Color.parseColor("#E74C3C"));
                    toast(msg, true);
                } else if (err != null) {
                    toast(getString(R.string.adb_switched_warn, err));
                } else {
                    toast("ADB " + getString(target ? R.string.adb_switched_on : R.string.adb_switched_off));
                }
            });
        }).start();
    }

    /**
     * 轮询等底层 USB 调试真正切到目标状态（每轮 300ms，约 5 秒）。
     *
     * 判定用 {@link AdbCtl#isUsbAdbActive()}：adbd 在跑 且 生效的 composition 带上/摘掉 adb。
     * 这类车机从下发到真正生效有抖动（要重新枚举一次），不能只查一次。
     */
    private boolean waitForUsbAdbActive(boolean target) {
        for (int i = 0; i < ADB_SETTLE_ROUNDS; i++) {
            if (AdbCtl.isUsbAdbActive() == target) return true;
            sleepQuietly(300);
        }
        return AdbCtl.isUsbAdbActive() == target;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void updateStatus() {
        int adbEnabled = Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0);
        Log.i(TAG, "当前ADB状态: " + (adbEnabled == 1 ? "已开启(1)" : "已关闭(0)"));

        // 状态行与开关都由 updateUsbDetail 在子线程读到底层真实状态后回主线程落定。
        // 这里不再按设置项直接切开关——否则「设置项开着、底层没开」会一直被显示成已开启。
        updateUsbDetail(adbEnabled == 1);
    }

    /**
     * 按**底层真实状态**落定 USB 调试开关与顶栏文案。
     * 切换进行中（adbSwitchBusy）保持不动，等切换流程自己收尾。
     */
    private void applyUsbAdbUi(boolean usbActive) {
        if (adbSwitchBusy) return;
        setSwitchChecked(swAdb, usbActive);
        // 刚切换失败时优先显示失败原因，别被常规状态文案立刻盖掉
        if (System.currentTimeMillis() < usbAdbFailUntilMs) {
            tvStatus.setText(usbAdbFailMsg);
            tvStatus.setTextColor(Color.parseColor("#E74C3C"));
            statusIndicator.setBackgroundColor(Color.parseColor("#E74C3C"));
            return;
        }
        if (usbActive) {
            tvStatus.setText(getString(R.string.status_adb_on));
            tvStatus.setTextColor(Color.parseColor("#27AE60"));
            statusIndicator.setBackgroundColor(Color.parseColor("#27AE60"));
        } else {
            tvStatus.setText(getString(R.string.status_adb_off));
            tvStatus.setTextColor(Color.parseColor("#E74C3C"));
            statusIndicator.setBackgroundColor(Color.parseColor("#E74C3C"));
        }
    }

    /**
     * 底层真实状态：composition / adbd / 调试口角色。
     * 只看 ADB_ENABLED 会出现「设置显示关、adbd 还在跑」的假关闭，这里把它显示出来。
     */
    private void updateUsbDetail(final boolean settingOn) {
        new Thread(() -> {
            String config = AdbCtl.sysUsbConfig();
            boolean running = AdbCtl.isAdbServiceRunning();
            UsbHw.Controller port = AdbCtl.debugPort();
            // 关了有线但无线还在用时，会故意保留 adbd：此时「设置项关 + adbd 在跑」是正常的，不算不一致
            final boolean keepAdbd = !settingOn && AdbCtl.wirelessNeedsAdbd(MainActivity.this);
            // 底层真实状态：adbd 在跑 且 生效的 composition 真的带上了 adb。
            // keepAdbd 时 adbd 继续跑但 composition 里没有 adb，usbActive 仍为 false，
            // 正好等于「有线确实关了」，因此不需要为它开特例。
            final boolean usbActive = AdbCtl.isUsbAdbActive();
            final boolean consistent = (usbActive == settingOn);
            final String state = AdbCtl.sysUsbState();
            final String text = getString(R.string.usb_detail_template,
                    config.isEmpty() ? "-" : config,
                    state.isEmpty() ? "-" : state,
                    getString(running ? R.string.usb_detail_running : R.string.usb_detail_stopped),
                    port == null ? getString(R.string.usb_detail_port_unknown)
                    : (port.mode.isEmpty() ? port.base + "(" + getString(R.string.unknown) + ")" : port.toString()),
                    keepAdbd ? getString(R.string.usb_detail_keep_adbd) : "");
            Log.i(TAG, "USB 底层状态: " + text + " | 设置项=" + (settingOn ? "开" : "关")
                    + " | 有线可用=" + usbActive + " | 一致=" + consistent);
            runOnUiThread(() -> {
                if (tvUsbDetail == null) return;
                tvUsbDetail.setText(text);
                tvUsbDetail.setTextColor(Color.parseColor(consistent ? "#888888" : "#E67E22"));
                applyUsbAdbUi(usbActive);
            });
        }).start();
    }

    /** 撤销 USB 调试授权前先确认：清空密钥后所有已授权的电脑都要重新确认。 */
    private void confirmRevokeUsbAuth() {
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.revoke_title))
                .setMessage(getString(R.string.revoke_message))
                .setNegativeButton(getString(R.string.cancel), null)
                .setPositiveButton(getString(R.string.revoke_confirm), (dialog, which) -> revokeUsbAuth())
                .show();
    }

    private void revokeUsbAuth() {
        Log.i(TAG, "========== 撤销 USB 调试授权 ==========");
        btnRevokeUsbAuth.setEnabled(false);
        btnRevokeUsbAuth.setText(getString(R.string.revoking));
        new Thread(() -> {
            final String err = AdbCtl.revokeUsbDebuggingKeys(MainActivity.this);
            runOnUiThread(() -> showRevokeResult(err));
        }).start();
    }

    /** Toast 已全局关闭，执行结果直接回写到按钮上，几秒后恢复原标题。 */
    private void showRevokeResult(String err) {
        btnRevokeUsbAuth.setEnabled(true);
        btnRevokeUsbAuth.setText(err == null ? getString(R.string.revoke_done) : err);
        usbPollHandler.postDelayed(() -> btnRevokeUsbAuth.setText(getString(R.string.revoke_usb_auth)), 2500);
    }

    /**
     * 切换 USB 调试。底层动作全部交给 AdbCtl 分档处理：
     * 默认只到 composition 档（LEVEL_CONFIG），不再把调试口切成 host，
     * 免得同口的 CarLife/AOA 一起失效。
     *
     * @return null 表示成功；否则为失败原因
     */
    private String setAdbEnabled(boolean enabled) {
        ContentResolver resolver = getContentResolver();
        int value = enabled ? 1 : 0;

        String err = applyAdbState(enabled);

        int actual = Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, -1);
        Log.i(TAG, "设置ADB状态: " + (enabled ? "开启" : "关闭") + " 期望=" + value + " 实际=" + actual);
        if (actual != value) {
            Log.w(TAG, "⚠️ 设置项写入失败！期望=" + value + "，实际=" + actual);
        }
        Log.i(TAG, err == null ? "✅ 设置成功！" : "⚠️ 设置完成但有告警: " + err);
        return err;
    }

    private String getLocalIpAddress() {
        String wifiIp = null;
        String ethIp = null;
        String usbIp = null;
        String otherIp = null;

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                String name = ni.getName();
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (name != null && name.startsWith("wlan")) {
                            wifiIp = ip;
                        } else if (name != null && (name.startsWith("eth") || name.startsWith("veth"))) {
                            ethIp = ip;
                        } else if (name != null && name.startsWith("usb")) {
                            usbIp = ip;
                        } else if (!name.startsWith("VLAN") && !name.startsWith("vt")) {
                            otherIp = ip;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "获取IP失败", e);
        }

        if (wifiIp != null) return wifiIp;
        if (ethIp != null) return ethIp;
        if (usbIp != null) return usbIp;
        if (otherIp != null) return otherIp;
        return getString(R.string.unknown);
    }

    private void updateWirelessStatus() {
        setSwitchChecked(swWireless, isPortOn(refreshWirelessText()));
        renderPairedDevices();
    }

    /**
     * 只刷新状态文案与 IP:端口，**不动开关**，返回当前端口。
     * 取消弹窗时要按「拨动前的状态」回退开关，不能让真实状态再把它覆盖回去。
     */
    private String refreshWirelessText() {
        String port = "";
        try {
            // 端口由 adbd 动态分配：优先无线调试的 TLS 端口，不再是固定 5555
            port = AdbCtl.effectivePort();
            Log.i(TAG, "当前无线ADB端口: " + port);

            if (isPortOn(port)) {
                String ip = getLocalIpAddress();
                tvWirelessStatus.setText(getString(R.string.status_on));
                tvWirelessStatus.setTextColor(Color.parseColor("#27AE60"));
                tvIpPort.setText(getString(R.string.ip_value, ip, port));
                tvIpPort.setTextColor(Color.parseColor("#4CAF50"));
            } else {
                tvWirelessStatus.setText(getString(R.string.status_off));
                tvWirelessStatus.setTextColor(Color.parseColor("#888888"));
                tvIpPort.setText(getString(R.string.ip_empty));
                tvIpPort.setTextColor(Color.parseColor("#888888"));
            }
        } catch (Exception e) {
            Log.e(TAG, "更新无线ADB状态失败", e);
        }
        return port == null ? "" : port;
    }

    /** 端口属性是否代表无线 ADB 已开启：-1/0/空都算关。 */
    private static boolean isPortOn(String port) {
        return port != null && !port.isEmpty() && !port.equals("-1") && !port.equals("0");
    }

    private void setWirelessAdb(boolean enabled) {
        // 记录用户意愿：后台 AdbService 据此在无线 ADB 被系统重置后自动重开；
        // 用户手动关闭时意愿同步置 false，不会被服务再拉起来。
        AdbCtl.setWirelessDesired(this, enabled);
        AdbCtl.setWirelessAdb(this, enabled);
    }

    /** 回退：开关拨回拨动前的状态，并按真实状态刷新文案。 */
    private void revertWirelessSwitch(boolean previous) {
        Log.i(TAG, "========== 切换无线ADB未生效，回退到: " + (previous ? "开" : "关") + " ==========");
        setSwitchChecked(swWireless, previous);
        refreshWirelessText();
    }

    private void applyWirelessAdb(boolean enabled, boolean previous) {
        Log.i(TAG, "========== " + (enabled ? "开启" : "关闭") + "无线ADB ==========");
        swWireless.setEnabled(false);
        tvWirelessStatus.setText(getString(enabled ? R.string.status_turning_on : R.string.status_turning_off));
        tvWirelessStatus.setTextColor(Color.parseColor("#888888"));
        new Thread(() -> {
            setWirelessAdb(enabled);
            runOnUiThread(() -> {
                final boolean ok = isPortOn(refreshWirelessText()) == enabled;
                // 下发失败就回退到拨动前的状态，避免开关停在假状态上
                if (!ok) revertWirelessSwitch(previous);
                swWireless.setEnabled(true);
                renderPairedDevices();
                toast(getString(ok ? (enabled ? R.string.wireless_switched_on : R.string.wireless_switched_off)
                        : (enabled ? R.string.wireless_switch_on_fail : R.string.wireless_switch_off_fail)));
            });
        }).start();
    }

    /** @param withQr true=二维码配对，false=配对码配对 */
    private void showPairingDialog(boolean withQr) {
        if (pairingDialog != null) closePairingDialog(true);
        dialogHandler.removeCallbacks(pairingCleanupRunnable);
        Log.i(TAG, "========== 打开配对窗口（withQr=" + withQr + "）==========");
        pairingWithQr = withQr;
        currentPairCode = "";

        View view = getLayoutInflater().inflate(R.layout.dialog_pairing, null);
        dialogPairQr = view.findViewById(R.id.iv_dialog_pair_qr);
        dialogPairCode = view.findViewById(R.id.tv_dialog_pair_code);
        dialogPairPort = view.findViewById(R.id.tv_dialog_pair_port);
        dialogCountdown = view.findViewById(R.id.tv_dialog_countdown);
        dialogPairQr.setVisibility(withQr ? View.INVISIBLE : View.GONE);
        dialogPairCode.setText(getString(R.string.generating));
        dialogPairCode.setTextColor(Color.parseColor("#888888"));
        dialogPairPort.setText(getString(R.string.pair_addr_waiting));
        dialogCountdown.setText(getString(R.string.pair_expire_in, WirelessPairingHelper.PAIRING_LINGER_MS / 1000));

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.setContentView(view);
        dialog.setCanceledOnTouchOutside(false);
        ((Button) view.findViewById(R.id.btn_dialog_cancel))
                .setOnClickListener(v -> closePairingDialog(true));
        dialog.setOnDismissListener(d -> {
            if (pairingDialog == dialog) closePairingDialog(true);
        });
        pairingDialog = dialog;
        dialog.show();

        final String ip = getLocalIpAddress();
        pairingHelper.startPairing(new WirelessPairingHelper.PairingCallback() {
            @Override
            public void onPairingCode(String code, int port) {
                runOnUiThread(() -> {
                    if (pairingDialog != dialog) return;
                    currentPairCode = code != null ? code : "";
                    dialogPairCode.setText(currentPairCode);
                    dialogPairCode.setTextColor(Color.parseColor("#4CAF50"));
                    if (pairingWithQr) showPairQr(currentPairCode);
                    if (port > 0) {
                        dialogPairPort.setText(getString(R.string.pair_addr, ip, port));
                        startDialogCountdown();
                    } else {
                        dialogPairPort.setText(getString(R.string.pair_addr_waiting_ip, ip));
                    }
                });
            }

            @Override
            public void onServiceName(String name) {
                // 拿到真实服务名后重画二维码，否则扫码时 adb 在 mDNS 里找不到这个服务
                runOnUiThread(() -> {
                    if (pairingDialog == dialog && pairingWithQr && !currentPairCode.isEmpty()) {
                        showPairQr(currentPairCode);
                    }
                });
            }

            @Override
            public void onPaired(String ip2) {
                runOnUiThread(() -> {
                    String client = ip2 != null ? ip2 : latestClientIp();
                    if (client != null && !client.isEmpty()) {
                        lastConnectedClientIp = client;
                        PairedDeviceStore.save(MainActivity.this, client, client);
                        // 系统侧凭证 key 要等它写盘后才拿得到，后台补写，供「忘记」时解绑
                        rememberSystemKey(client);
                    }
                    dialogHandler.removeCallbacks(pairingCleanupRunnable);
                    if (pairingDialog != null) closePairingDialog(true);
                    else pairingHelper.stopPairing();
                    renderPairedDevices();
                    updateWirelessStatus();
                });
            }

            @Override
            public void onPairingSuccess() {
                runOnUiThread(() -> {
                    if (pairingDialog != dialog) return;
                    Log.i(TAG, "配对握手成功，立即关闭配对窗口");
                    closePairingDialog(false);
                    // 配对服务可以关了，但保留广播监听以便记录随后发起连接的新设备
                    pairingHelper.stopPairingService();
                    pairingCleanupRunnable = () -> pairingHelper.stopPairing();
                    dialogHandler.postDelayed(pairingCleanupRunnable, 30000);
                });
            }

            @Override
            public void onPairingExpired() {
                runOnUiThread(() -> {
                    if (pairingDialog == dialog) closePairingDialog(true);
                });
            }

            @Override
            public void onError(String msg) {
                runOnUiThread(() -> {
                    if (pairingDialog != dialog) return;
                    dialogPairCode.setText(getString(R.string.pair_failed));
                    dialogPairCode.setTextColor(Color.parseColor("#E74C3C"));
                    dialogPairPort.setText(msg);
                    dialogPairQr.setVisibility(View.GONE);
                    dialogHandler.postDelayed(() -> {
                        if (pairingDialog == dialog) closePairingDialog(true);
                    }, 2500);
                });
            }
        });
    }

    /** 关闭配对弹窗；stopPairing=false 时只关界面，继续监听连接结果。 */
    private void closePairingDialog(boolean stopPairing) {
        if (pairingDialog == null) return;
        android.app.Dialog d = pairingDialog;
        pairingDialog = null;
        d.setOnDismissListener(null);
        d.dismiss();
        dialogHandler.removeCallbacks(dialogCountdownRunnable);
        currentPairCode = "";
        btnGenPair.setEnabled(true);
        btnPairQr.setEnabled(true);
        if (stopPairing) {
            dialogHandler.removeCallbacks(pairingCleanupRunnable);
            pairingHelper.stopPairing();
        }
        Log.i(TAG, "配对窗口已关闭" + (stopPairing ? "，配对服务已停止" : "，继续监听连接结果"));
    }

    /** 配对信息开始倒计时的同时刷新窗口里的剩余秒数。 */
    private void startDialogCountdown() {
        dialogHandler.removeCallbacks(dialogCountdownRunnable);
        final long deadline = android.os.SystemClock.elapsedRealtime()
                + WirelessPairingHelper.PAIRING_LINGER_MS;
        dialogCountdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (pairingDialog == null || !pairingDialog.isShowing()) return;
                long left = deadline - android.os.SystemClock.elapsedRealtime();
                if (left <= 0) {
                    dialogCountdown.setText(getString(R.string.pair_expired));
                    return;
                }
                dialogCountdown.setText(getString(R.string.pair_remaining, ((left + 999) / 1000)));
                dialogHandler.postDelayed(this, 1000);
            }
        };
        dialogCountdownRunnable.run();
    }

    /** 展示配对二维码；生成失败时隐藏并提示。 */
    private void showPairQr(String code) {
        if (dialogPairQr == null) return;
        // 服务名优先用 mDNS 上 adbd 真实注册的那个，拿不到才退回 adb-<serial>
        String svc = pairingHelper != null ? pairingHelper.pairingServiceName() : null;
        if (svc == null || svc.isEmpty()) svc = fallbackPairingServiceName();
        android.graphics.Bitmap bmp = QrUtil.pairingQr(svc, code, 512);
        if (bmp == null) {
            dialogPairQr.setVisibility(View.GONE);
            toast(getString(R.string.qr_gen_failed));
            return;
        }
        dialogPairQr.setImageBitmap(bmp);
        dialogPairQr.setVisibility(View.VISIBLE);
    }

    /** adbd 重启后配对码与配对端口都作废，直接关掉配对窗口。 */
    private void markPairCodeStale() {
        if (pairingDialog != null && pairingDialog.isShowing()) {
            pairingDialog.dismiss();
        }
        Log.i(TAG, "adbd 已重启，配对窗口已关闭");
    }

    /**
     * 配对二维码里的服务名兜底值：`adb-<serial>`。
     * adbd 实际注册的 mDNS 名可能还带随机后缀，能用发现到的真名就别用它。
     */
    private String fallbackPairingServiceName() {
        String serial = execReadLine("getprop", "ro.serialno");
        if (serial == null) serial = "";
        serial = serial.trim();
        return serial.isEmpty() ? "adb" : "adb-" + serial;
    }

    /**
     * 把刚配对上的设备与系统侧凭证 key 关联起来：
     * 取「系统已配对列表里有、本地档案里没有」的那一个 key，写回本地档案。
     */
    private void rememberSystemKey(String name) {
        new Thread(() -> {
            java.util.List<String> keys = AdbCtl.pairedDeviceKeys();
            java.util.List<String> known = PairedDeviceStore.knownKeys(MainActivity.this);
            String fresh = "";
            for (String k : keys) {
                if (!known.contains(k)) {
                    fresh = k;
                    break;
                }
            }
            if (fresh.isEmpty()) return;
            final String key = fresh;
            runOnUiThread(() -> PairedDeviceStore.updateKey(MainActivity.this, name, key));
        }).start();
    }

    /**
     * 忘记设备：**先删系统侧配对凭证**（等价开发者选项里的「忘记」），再移除本地档案。
     * 只删本地记录的话，电脑那边的凭证还在、照样能连上，属于假解绑。
     */
    private void forgetDevice(PairedDeviceStore.Device d, android.widget.TextView forgetView) {
        if (forgetView != null) forgetView.setEnabled(false);
        new Thread(() -> {
            String key = d.sysKey;
            if ((key == null || key.isEmpty())) {
                // 本地没记下 key：系统侧只有一条配对记录时可以确定就是它
                java.util.List<String> keys = AdbCtl.pairedDeviceKeys();
                if (keys.size() == 1) key = keys.get(0);
            }
            final String err = (key == null || key.isEmpty())
                    ? getString(R.string.unpaired_local_only) : AdbCtl.unpairDevice(MainActivity.this, key);
            runOnUiThread(() -> {
                PairedDeviceStore.remove(MainActivity.this, d.name);
                renderPairedDevices();
                toast(err == null ? getString(R.string.unpaired_ok, d.name) : err, true);
            });
        }).start();
    }

    /** 最近一个无线客户端 IP；没有连接时返回空串。 */
    private String latestClientIp() {
        java.util.List<String> clients = getWirelessClients();
        return clients.isEmpty() ? "" : clients.get(0);
    }

    /**
     * 渲染「已配对的设备」列表：本地档案 + 系统侧配对凭证（本地没记录的也列出来，
     * 这样即使本地档案丢了，照样能解除系统里的配对）。在线状态以当前连接为准。
     *
     * 读系统列表涉及 binder 调用与连接扫描，放子线程，拿到结果再回主线程渲染。
     */
    private void renderPairedDevices() {
        new Thread(() -> {
            java.util.List<PairedDeviceStore.Device> rows =
                    new java.util.ArrayList<>(PairedDeviceStore.list(MainActivity.this));
            java.util.List<String> online = getWirelessClients();

            java.util.Set<String> known = new java.util.HashSet<>();
            for (PairedDeviceStore.Device d : rows) {
                if (d.sysKey != null && !d.sysKey.isEmpty()) known.add(d.sysKey);
            }
            for (String k : AdbCtl.pairedDeviceKeys()) {
                if (known.contains(k)) continue;
                String shown = getString(R.string.system_key, (k.length() > 12 ? k.substring(0, 12) + "…" : k));
                rows.add(new PairedDeviceStore.Device(shown, "", 0L, k));
            }

            runOnUiThread(() -> renderPairedRows(rows, online));
        }).start();
    }

    private void renderPairedRows(java.util.List<PairedDeviceStore.Device> all,
                                  java.util.List<String> online) {
        llPairedDevices.removeAllViews();
        tvPairedEmpty.setVisibility(all.isEmpty() ? View.VISIBLE : View.GONE);

        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (10 * density);
        for (PairedDeviceStore.Device d : all) {
            android.widget.LinearLayout row = new android.widget.LinearLayout(this);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setPadding(0, pad, 0, pad);

            android.widget.TextView name = new android.widget.TextView(this);
            name.setText(d.name);
            name.setTextSize(16);
            name.setTextColor(Color.parseColor("#FFFFFF"));
            name.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            android.widget.TextView state = new android.widget.TextView(this);
            boolean isOnline = online.contains(d.ip);
            state.setText(getString(isOnline ? R.string.connected : R.string.disconnected));
            state.setTextSize(14);
            state.setTextColor(Color.parseColor(isOnline ? "#4CAF50" : "#888888"));

            android.widget.TextView forget = new android.widget.TextView(this);
            forget.setText(getString(R.string.forget));
            forget.setTextSize(14);
            forget.setTextColor(Color.parseColor("#1976D2"));
            forget.setPadding((int) (14 * density), 0, 0, 0);
            forget.setOnClickListener(v -> forgetDevice(d, forget));

            row.addView(name);
            row.addView(state);
            row.addView(forget);
            llPairedDevices.addView(row);
        }
    }

    private void startUsbPolling() {
        stopUsbPolling();
        usbPollRunnable = new Runnable() {
            @Override
            public void run() {
                new Thread(() -> {
                    updateConnectionStatus();
                    // updateStatus() 会直接改 tvStatus 等控件，必须回主线程
                    runOnUiThread(() -> updateStatus());
                    usbPollHandler.postDelayed(this, 2000);
                }).start();
            }
        };
        usbPollHandler.postDelayed(usbPollRunnable, 2000);
    }

    private void stopUsbPolling() {
        if (usbPollRunnable != null) {
            usbPollHandler.removeCallbacks(usbPollRunnable);
            usbPollRunnable = null;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startUsbPolling();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopUsbPolling();
        // 不能在这里关闭配对：系统弹出的「允许通过此网络进行无线调试」确认框会让本页
        // 短暂 onPause，但它不是用户离开页面。若此时 closePairingDialog(true) 会注销
        // 广播接收器并 disablePairing，而系统配对服务是异步启动的，随后发出的配对码
        // 就再也收不到，重开时又因旧会话未结束拿不到新码。真正离开放到 onStop 处理。
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 与系统配对弹窗一致：真正离开页面即结束本次配对，配对端口不再有效
        if (pairingDialog != null) closePairingDialog(true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (pairingDialog != null) closePairingDialog(true);
        dialogHandler.removeCallbacks(pairingCleanupRunnable);
        if (pairingHelper != null) {
            pairingHelper.stopPairing();
        }
    }

}