package com.qianxian.adbmanager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * 无线调试配对辅助类。
 *
 * 车机（Android 11，RQ3A.211001.001）实测的配对广播流程：
 * 1) 调用 enablePairingByPairingCode() 后，系统先随机生成 6 位配对码，通过
 *    ACTION_WIRELESS_PAIRING_RESULT + status=3 + pairing_code 广播；
 * 2) adbd 的配对服务启动后，再通过 ACTION_WIRELESS_PAIRING_RESULT + status=4 + adb_port
 *    广播真正的“配对端口”（与 TLS 连接端口不同）；
 * 3) ACTION_WIRELESS_STATUS + status=4/5 广播的是 TLS 连接端口的状态变化，与配对码无关；
 *    且 4/5 的语义随 ROM 变化（目标车机 4=已连接、5=已断开，AOSP 常见 4=ADB_PORT、
 *    5=CONNECTED），不能直接当作“配对成功”，必须以实际客户端连接为准。
 *
 * 之前只监听 ACTION_WIRELESS_STATUS，收到的 status=4 不属于配对码，导致一直超时“生成失败”。
 */
public class WirelessPairingHelper {

    private static final String TAG = "AdbManager.Pairing";

    /** 配对结果广播：status=3 携带 pairing_code，status=4 携带配对端口 adb_port */
    public static final String ACTION_WIRELESS_PAIRING_RESULT =
            "com.android.server.adb.WIRELESS_DEBUG_PAIRING_RESULT";
    /**
     * 无线调试连接状态广播。status 的 4/5 含义随 ROM 不同（目标车机 4=已连接、5=已断开），
     * 只能作为“可能已连接”的线索，最终以 adbd 上是否存在 ESTABLISHED 客户端为准。
     */
    public static final String ACTION_WIRELESS_STATUS =
            "com.android.server.adb.WIRELESS_DEBUG_STATUS";

    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_PAIRING_CODE = "pairing_code";
    public static final String EXTRA_ADB_PORT = "adb_port";

    /** AdbManager.WIRELESS_STATUS_FAIL：配对失败 */
    public static final int STATUS_FAIL = 0;
    /** AdbManager.WIRELESS_STATUS_SUCCESS：配对握手成功（此时尚未建立 adb 连接） */
    public static final int STATUS_SUCCESS = 1;
    /** AdbManager.WIRELESS_STATUS_CANCELED：配对被取消 */
    public static final int STATUS_CANCELED = 2;
    /** AdbManager.WIRELESS_STATUS_ADB_PORT：配对结果广播带配对端口；部分 ROM 会把它发到状态广播上 */
    public static final int STATUS_ADB_PORT = 4;
    /** AOSP 语义的 CONNECTED；目标车机把 5 用作断开，因此同样不能单独采信 */
    public static final int STATUS_CONNECTED = 5;

    /** 配对服务在 mDNS 上注册的类型，用于兜底获取配对端口 */
    private static final String NSD_PAIRING_SERVICE_TYPE = "_adb-tls-pairing._tcp";
    private static final long PAIRING_TIMEOUT_MS = 15000;
    private static final long PORT_FALLBACK_DELAY_MS = 1200;
    /** 服务解析失败后的重试次数与间隔：NSD 首次解析偶发失败，重试可避免兜底直接失效。 */
    private static final int MAX_RESOLVE_RETRIES = 2;
    private static final long RESOLVE_RETRY_DELAY_MS = 800;
    /** 先 disable 旧会话后，给系统留出收尾时间再请求新码，否则新请求会被旧会话吞掉。 */
    private static final long ENABLE_DELAY_MS = 400;
    /** 配对码已给出后的最长保留时间：给电脑留出执行 `adb pair` 的窗口，到期自动取消配对。 */
    public static final long PAIRING_LINGER_MS = 180000;

    public interface PairingCallback {
        void onPairingCode(String code, int port);

        void onError(String msg);

        /** 客户端完成配对并建立连接。ip 为对端 IP，可能为 null。 */
        default void onPaired(String ip) {
        }

        /** 配对信息保留时间到期，配对服务即将被关闭。 */
        default void onPairingExpired() {
        }

        /** 配对握手成功（系统已认可对端密钥，但客户端可能还没发起 adb 连接）。 */
        default void onPairingSuccess() {
        }

        /** 拿到 mDNS 上真实的配对服务名（二维码要用它，不能靠拼字符串猜）。 */
        default void onServiceName(String name) {
        }
    }

    private final Context context;
    private PairingCallback callback;
    private BroadcastReceiver receiver;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable timeoutRunnable;
    private Runnable portFallbackRunnable;
    private Runnable lingerRunnable;
    /** 延迟请求系统生成新码的任务；配对被取消时要一并撤掉，避免取消后仍触发新会话。 */
    private Runnable enableRunnable;

    private String pairingCode;
    private int pairingPort = -1;
    private boolean codeNotified;
    private boolean pairedNotified;
    /** 本次会话是否已收到系统配对握手成功（PAIRING_RESULT + status=SUCCESS）。 */
    private boolean pairingSucceeded;
    /** 会话代号：异步确认客户端连接的结果只在同一会话内生效，避免旧结果串到新会话。 */
    private int sessionId;
    /** mDNS 上真实的配对服务名（adbd 自己注册的），二维码必须用它。 */
    private String pairingServiceName;

    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener discoveryListener;
    /** 正在解析的服务名，避免对同一个服务重复调用 resolveService。 */
    private final java.util.Set<String> resolvingServices = new java.util.HashSet<>();
    private int resolveRetries;
    /** 本次配对开始前已连着的客户端；只有新出现的连接才算本次配对结果。 */
    private final java.util.Set<String> baselineClients = new java.util.HashSet<>();
    private boolean baselineCaptured;

    public WirelessPairingHelper(Context ctx) {
        this.context = ctx.getApplicationContext();
    }

    /**
     * 启动配对：先关掉系统侧可能残留的旧配对会话 -> 开启无线调试 -> 请求生成新码 -> 等待系统广播。
     *
     * 关键：系统配对会话由 adbd 独立管理、自带约 3 分钟生命周期。若旧会话未结束就再次调用
     * enablePairingByPairingCode()，系统会认为配对已在进行中而不再生成新码、也不再广播，
     * 弹窗便会一直停在「生成中」。因此每次开始都必须先 disablePairing 清掉旧会话，
     * 并给 adbd 留出收尾时间后再请求新码。
     */
    public void startPairing(PairingCallback cb) {
        this.callback = cb;
        this.pairingCode = null;
        this.pairingPort = -1;
        this.codeNotified = false;
        this.pairedNotified = false;
        this.pairingSucceeded = false;
        this.pairingServiceName = null;
        this.sessionId++;
        this.baselineClients.clear();
        this.baselineCaptured = false;
        // 清掉上一次会话可能残留的发现任务，避免旧回调改到本次会话的状态
        stopPortDiscovery();
        final int sid = this.sessionId;
        new Thread(() -> {
            final java.util.Set<String> base =
                    new java.util.HashSet<>(AdbCtl.activeClients());
            handler.post(() -> {
                if (sid != sessionId) return;
                baselineClients.clear();
                baselineClients.addAll(base);
                baselineCaptured = true;
            });
        }, "pairing-baseline-clients").start();

        // 清掉上一次配对残留的会话与回调：先关系统配对服务，再留出时间让 adbd 收尾。
        // 必须在 registerReceiver 之前做，避免旧广播在本次回调里串味。
        stopPairingService();
        Log.i(TAG, "已请求关闭旧配对会话，等待 adbd 收尾后生成新码");

        try {
            android.provider.Settings.Global.putInt(
                    context.getContentResolver(), "adb_wifi_enabled", 1);
            Log.i(TAG, "已开启系统无线调试(adb_wifi_enabled=1)");
        } catch (Exception e) {
            Log.w(TAG, "开启无线调试失败(可能需要系统签名)", e);
        }

        registerReceiver();

        timeoutRunnable = () -> {
            if (pairingCode != null) {
                // 码已经给出去了，别马上取消配对——留一段时间给电脑执行 adb pair，
                // 到期再收尾（否则配对服务会一直开着，等于长期暴露一个配对入口）。
                Log.w(TAG, "超时未等到配对端口广播，使用当前已知端口=" + pairingPort);
                notifyCode(pairingCode, pairingPort);
                scheduleLinger();
            } else {
                // 连码都没拿到：这次配对已经没有意义，必须 disablePairing 收尾
                onError(context.getString(R.string.err_no_code_timeout));
            }
        };
        handler.postDelayed(timeoutRunnable, PAIRING_TIMEOUT_MS);

        enableRunnable = () -> {
            try {
                Object svc = getAdbManagerBinder();
                if (svc == null) {
                    onError(context.getString(R.string.err_no_service_signature));
                    return;
                }
                Method m = svc.getClass().getMethod("enablePairingByPairingCode");
                m.invoke(svc);
                Log.i(TAG, "已请求系统生成新配对码，等待系统广播...");
            } catch (Exception e) {
                Log.e(TAG, "enablePairingByPairingCode 失败", e);
                onError(context.getString(R.string.err_call_pair_failed, e.getMessage()));
            }
        };
        handler.postDelayed(enableRunnable, ENABLE_DELAY_MS);
    }

    /** mDNS 上真实的配对服务名；尚未发现到时返回 null（调用方用 `adb-<serial>` 兜底）。 */
    public String pairingServiceName() {
        return pairingServiceName;
    }

    public void stopPairing() {
        handler.removeCallbacks(timeoutRunnable);
        handler.removeCallbacks(portFallbackRunnable);
        handler.removeCallbacks(lingerRunnable);
        handler.removeCallbacks(enableRunnable);
        stopPortDiscovery();
        stopPairingService();
        unregister();
    }

    /** 只关闭系统配对服务，保留广播监听以便继续接收配对后的 CONNECTED 事件。 */
    public void stopPairingService() {
        try {
            Object svc = getAdbManagerBinder();
            if (svc != null) {
                Method m = svc.getClass().getMethod("disablePairing");
                m.invoke(svc);
            }
        } catch (Exception e) {
            Log.e(TAG, "disablePairing 失败", e);
        }
    }

    /**
     * 处理系统广播。配对结果广播里才带配对端口；连接状态广播里的端口是已建立的连接端口，
     * 两者容易混淆，因此只取 ACTION_WIRELESS_PAIRING_RESULT 的端口。
     */
    private void handleBroadcast(Intent intent) {
        final String action = intent.getAction();
        final int status = intent.getIntExtra(EXTRA_STATUS, -1);
        final String code = intent.getStringExtra(EXTRA_PAIRING_CODE);
        final int port = intent.getIntExtra(EXTRA_ADB_PORT, -1);
        Log.i(TAG, "收到广播: action=" + action + " status=" + status
                + " pairing_code=" + code + " adb_port=" + port);

        boolean isPairingResult = ACTION_WIRELESS_PAIRING_RESULT.equals(action);

        // 配对结果广播里的成功/失败/取消：系统已完成（或终止）密钥交换，
        // 原生 Settings 就是收到 SUCCESS 后立刻关掉配对弹窗。
        if (isPairingResult) {
            if (status == STATUS_SUCCESS) {
                pairingSucceeded = true;
                Log.i(TAG, "配对握手成功");
                if (callback != null) callback.onPairingSuccess();
                return;
            }
            if (status == STATUS_FAIL || status == STATUS_CANCELED) {
                onError(context.getString(status == STATUS_CANCELED ? R.string.pair_canceled : R.string.pair_failed));
                return;
            }
        }

        // 连接状态广播只能当作“可能已连接”的线索：目标车机把它里面的 5 用作断开，
        // 部分 ROM 又把 4（ADB_PORT）发到这个 action 上。若直接回调 onPaired，界面会
        // 关闭弹窗并 disablePairing，尚未完成的 adb pair 会被中断。
        // 因此要求本次会话已出码或握手成功，再用 adbd 上真实的 ESTABLISHED 客户端确认。
        if (!isPairingResult && (status == STATUS_CONNECTED || status == STATUS_ADB_PORT)
                && !pairedNotified && callback != null) {
            if (!pairingSucceeded && !codeNotified) {
                Log.i(TAG, "本次配对尚未出码，忽略连接状态广播 status=" + status);
            } else {
                confirmClientBeforeNotifyPaired(intent.getStringExtra("client_ip"));
            }
        }

        if (code != null && !code.isEmpty()) {
            pairingCode = code;
        }
        if (isPairingResult && port > 0 && port <= 65535) {
            pairingPort = port;
        }

        if (pairingCode == null) {
            return;
        }
        if (pairingPort > 0) {
            notifyCode(pairingCode, pairingPort);
        } else if (!codeNotified) {
            // 配对码先到、端口后到：先把码回调出去，再延迟用 mDNS 兜底查询端口
            notifyCode(pairingCode, -1);
        }
        // 无论系统是否已给出端口，都要发现真实服务名：端口只用于手动配对，
        // 二维码的 S 字段必须是 adbd 在 mDNS 上注册的名字（可能带随机后缀）。
        scheduleServiceDiscovery();
    }

    /**
     * 用 adbd 上实际存在的客户端确认连接状态广播。
     *
     * 状态广播的 4/5 语义不可靠，只有真的存在 ESTABLISHED 的无线客户端才算配对完成；
     * 断开或仅表示端口变化的事件不会在这里产生 onPaired。读取连接表放到后台线程，
     * 结果回到主线程并校验会话代号，避免旧会话的结果串到新会话。
     */
    private void confirmClientBeforeNotifyPaired(final String broadcastIp) {
        final int sid = sessionId;
        new Thread(() -> {
            final java.util.List<String> clients = AdbCtl.activeClients();
            handler.post(() -> {
                if (sid != sessionId || pairedNotified || callback == null) return;
                java.util.List<String> fresh = new java.util.ArrayList<>();
                for (String client : clients) {
                    if (!baselineCaptured || !baselineClients.contains(client)) {
                        fresh.add(client);
                    }
                }
                if (fresh.isEmpty()) {
                    Log.i(TAG, "没有新出现的客户端连接，忽略（断开、端口事件或已连接的旧客户端）");
                    return;
                }
                pairedNotified = true;
                String ip = broadcastIp != null && fresh.contains(broadcastIp)
                        ? broadcastIp : fresh.get(0);
                Log.i(TAG, "确认新客户端已连接: " + ip);
                callback.onPaired(ip);
            });
        }, "pairing-client-check").start();
    }

    /**
     * 安排一次服务发现：既在系统未广播端口时补端口，也获取二维码所需的真实服务名。
     * 与端口是否已知解耦，避免“拿到端口就停止发现”导致二维码只能写入猜测的名字。
     */
    private void scheduleServiceDiscovery() {
        if (discoveryListener != null) return;
        if (pairingServiceName != null && pairingPort > 0) return;
        handler.removeCallbacks(portFallbackRunnable);
        portFallbackRunnable = this::startPortDiscovery;
        handler.postDelayed(portFallbackRunnable, PORT_FALLBACK_DELAY_MS);
    }

    /** 回调配对信息；port<=0 表示端口尚未拿到，拿到后会再次回调 */
    private void notifyCode(String code, int port) {
        if (callback == null) return;
        codeNotified = true;
        if (port > 0) {
            handler.removeCallbacks(timeoutRunnable);
            scheduleLinger();
            // 服务名和端口都已具备时及时收掉发现，避免多播继续跑
            stopDiscoveryIfComplete();
        }
        Log.i(TAG, "回调配对信息: code=" + code + " port=" + port);
        callback.onPairingCode(code, port);
    }

    /** 配对信息给出后开始倒计时，到期通知上层并关闭配对服务。 */
    private void scheduleLinger() {
        handler.removeCallbacks(lingerRunnable);
        lingerRunnable = () -> {
            Log.w(TAG, "配对信息已超时，关闭配对服务");
            if (callback != null) callback.onPairingExpired();
            stopPairing();
        };
        handler.postDelayed(lingerRunnable, PAIRING_LINGER_MS);
    }

    /** 发现配对服务：获取真实服务名，并在系统未广播端口时补端口 */
    private void startPortDiscovery() {
        if (discoveryListener != null) return;
        if (pairingServiceName != null && pairingPort > 0) return;
        try {
            nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            final String serial = readSerial();
            resolveRetries = 0;
            discoveryListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onStartDiscoveryFailed(String type, int err) {
                    Log.w(TAG, "mDNS 启动失败: " + type + " err=" + err);
                    discoveryListener = null;
                }

                @Override
                public void onStopDiscoveryFailed(String type, int err) {
                }

                @Override
                public void onDiscoveryStarted(String type) {
                    Log.i(TAG, "mDNS 开始搜索配对服务: " + type);
                }

                @Override
                public void onDiscoveryStopped(String type) {
                }

                @Override
                public void onServiceLost(NsdServiceInfo info) {
                }

                @Override
                public void onServiceFound(NsdServiceInfo info) {
                    String name = info.getServiceName();
                    int port = info.getPort();
                    Log.i(TAG, "mDNS 发现服务: " + name + " port=" + port);
                    if (serial != null && !serial.isEmpty() && name != null
                            && !name.contains(serial)) {
                        Log.i(TAG, "非本机配对服务，忽略: " + name);
                        return;
                    }
                    // 二维码里的服务名必须是 adbd 真实注册的这个，拼出来的名字对不上就扫不了
                    if (name != null && !name.isEmpty()) {
                        pairingServiceName = name;
                        if (callback != null) {
                            handler.post(() -> callback.onServiceName(name));
                        }
                    }
                    if (port <= 0 && pairingPort <= 0) {
                        // onServiceFound 通常只给未解析信息（端口为 0），必须 resolve 后才能拿到端口
                        resolvePairingService(info);
                        return;
                    }
                    pairingPort = port > 0 ? port : pairingPort;
                    handler.post(() -> {
                        if (pairingCode != null) {
                            notifyCode(pairingCode, pairingPort);
                        }
                        stopDiscoveryIfComplete();
                    });
                }
            };
            nsdManager.discoverServices(NSD_PAIRING_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Exception e) {
            discoveryListener = null;
            Log.w(TAG, "mDNS 发现配对服务失败", e);
        }
    }

    /** 解析服务以取得主机与端口；onServiceFound 的信息通常不含有效端口。 */
    private void resolvePairingService(NsdServiceInfo info) {
        if (nsdManager == null) return;
        final String name = info.getServiceName();
        if (name != null && !resolvingServices.add(name)) return;
        try {
            nsdManager.resolveService(info, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    if (name != null) resolvingServices.remove(name);
                    Log.w(TAG, "mDNS 解析服务失败: " + name + " err=" + errorCode);
                    if (resolveRetries >= MAX_RESOLVE_RETRIES) return;
                    resolveRetries++;
                    handler.postDelayed(() -> {
                        if (discoveryListener != null) resolvePairingService(serviceInfo);
                    }, RESOLVE_RETRY_DELAY_MS);
                }

                @Override
                public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    if (name != null) resolvingServices.remove(name);
                    final int resolvedPort = serviceInfo.getPort();
                    Log.i(TAG, "mDNS 解析完成: " + serviceInfo.getServiceName()
                            + " port=" + resolvedPort);
                    if (resolvedPort <= 0) return;
                    handler.post(() -> {
                        // 发现可能已被关闭（配对结束或已从其他来源拿到端口），忽略迟到结果
                        if (discoveryListener == null) return;
                        pairingPort = resolvedPort;
                        if (pairingCode != null) {
                            notifyCode(pairingCode, pairingPort);
                        }
                        stopDiscoveryIfComplete();
                    });
                }
            });
        } catch (Exception e) {
            if (name != null) resolvingServices.remove(name);
            Log.w(TAG, "调用 resolveService 失败", e);
        }
    }

    /** 服务名与端口都拿到后停止发现，避免多播长期运行。 */
    private void stopDiscoveryIfComplete() {
        if (pairingServiceName != null && pairingPort > 0) stopPortDiscovery();
    }

    private void stopPortDiscovery() {
        if (nsdManager != null && discoveryListener != null) {
            try {
                nsdManager.stopServiceDiscovery(discoveryListener);
            } catch (Exception ignore) {
            }
        }
        discoveryListener = null;
        resolvingServices.clear();
    }

    /** 读取本机序列号，用于过滤 mDNS 服务（服务名形如 adb-<serial>-xxxx） */
    private String readSerial() {
        try {
            java.lang.Process p = new ProcessBuilder("getprop", "ro.serialno")
                    .redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String value = br.readLine();
            p.waitFor();
            return value != null ? value.trim() : "";
        } catch (Exception e) {
            Log.w(TAG, "读取序列号失败", e);
            return "";
        }
    }

    private Object getAdbManagerBinder() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, "adb");
        if (binder == null) return null;
        Class<?> stub = Class.forName("android.debug.IAdbManager$Stub");
        Method asInterface = stub.getMethod("asInterface", IBinder.class);
        return asInterface.invoke(null, binder);
    }

    private void registerReceiver() {
        // 防御性注销，避免上一次会话的接收器残留导致重复注册 / 广播串味。
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (Exception ignore) {}
            receiver = null;
        }
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                handleBroadcast(intent);
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_WIRELESS_PAIRING_RESULT);
        f.addAction(ACTION_WIRELESS_STATUS);
        try {
            context.registerReceiver(receiver, f, "android.permission.MANAGE_DEBUGGING", null);
        } catch (Exception e) {
            // 带权限注册失败时降级为普通注册
            Log.w(TAG, "带权限注册失败，降级为普通注册", e);
            context.registerReceiver(receiver, f);
        }
    }

    private void unregister() {
        // 让仍在后台确认客户端连接的任务失效，避免停止后再回调旧的配对结果
        sessionId++;
        handler.removeCallbacks(timeoutRunnable);
        handler.removeCallbacks(portFallbackRunnable);
        handler.removeCallbacks(lingerRunnable);
        handler.removeCallbacks(enableRunnable);
        stopPortDiscovery();
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (Exception ignore) {}
            receiver = null;
        }
    }

    private void onError(String msg) {
        Log.e(TAG, msg);
        unregister();
        if (callback != null) callback.onError(msg);
    }
}
