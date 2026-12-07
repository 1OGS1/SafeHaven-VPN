package ru.myvpn.client;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager.NameNotFoundException;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;

import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.OverrideOptions;
import io.nekohasekai.libbox.SetupOptions;
import io.nekohasekai.libbox.TunOptions;

import java.time.Instant;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class TunnelService extends VpnService {
    static final String CONNECT = "ru.myvpn.client.CONNECT";
    static final String DISCONNECT = "ru.myvpn.client.DISCONNECT";
    enum Phase { IDLE, CONNECTING, CONNECTED, STOPPING }
    record State(Phase phase, String message, String balance) { }
    static volatile State state = new State(Phase.IDLE, null, null);
    private static boolean initialized;
    private final ExecutorService core = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService requests = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService probeWorker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable probeTimeout = this::onProbeTimeout;
    private CommandServer engine;
    private volatile TunnelPlatform platform;
    private ParcelFileDescriptor tunnel;
    private SharedPreferences preferences;
    private String renewsAt;
    private String connectionMessage;
    private volatile boolean stopping;

    static boolean isRunning() { return state.phase() != Phase.IDLE; }

    static void clearIdleMessage() {
        if (!isRunning()) state = new State(Phase.IDLE, null, null);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && DISCONNECT.equals(intent.getAction())) {
            disconnect();
            return START_NOT_STICKY;
        }
        if (intent == null || !CONNECT.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (preferences != null) return START_NOT_STICKY;
        preferences = getSharedPreferences("account", MODE_PRIVATE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("vpn", "Подключение VPN", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent disconnect = PendingIntent.getService(this, 0,
            new Intent(this, TunnelService.class).setAction(DISCONNECT), PendingIntent.FLAG_IMMUTABLE);
        var notice = new android.app.Notification.Builder(this, "vpn")
            .setContentTitle(getString(R.string.app_name)).setContentText("Открой приложение для управления VPN")
            .addAction(new android.app.Notification.Action.Builder(null, "Отключить", disconnect).build())
            .setContentIntent(open).setSmallIcon(R.drawable.ic_vpn_status).setOngoing(true).build();
        try {
            startForeground(10, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
        } catch (IllegalStateException | SecurityException error) {
            finish("Android не смог запустить VPN.", null);
            return START_NOT_STICKY;
        }
        requests.execute(this::loadAccess);
        return START_NOT_STICKY;
    }

    private void loadAccess() {
        try {
            JSONObject access = access();
            if (stopping) return;
            String balance = AccountApi.balance(access);
            String accessState = access.getString("state");
            if (!"active".equals(accessState)) {
                finish("exhausted".equals(accessState) ? "Лимит исчерпан." : "Доступ к VPN временно недоступен.", balance);
                return;
            }
            renewsAt = access.getString("renewsAt");
            JSONObject profile = access.getJSONObject("profile");
            synchronized (this) {
                if (!stopping) core.execute(() -> start(profile, balance));
            }
        } catch (AccountApi.Failure error) {
            if (error.status == 401 && !stopping) preferences.edit().remove("token").apply();
            finish(error.getMessage(), null);
        } catch (Exception error) {
            finish("Не удалось получить настройки VPN.", null);
        }
    }

    private void start(JSONObject profile, String balance) {
        if (stopping) return;
        try {
            setup();
            platform = new TunnelPlatform(this);
            engine = Libbox.newCommandServer(platform, platform);
            engine.start();
            engine.startOrReloadService(config(profile).toString(), new OverrideOptions());
            synchronized (this) {
                if (stopping) return;
                state = new State(Phase.CONNECTING, "Проверяю связь через VPN…", balance);
                main.postDelayed(probeTimeout, 18_000);
                probeWorker.execute(this::checkTunnel);
            }
        } catch (Exception | LinkageError error) {
            Log.w("MyVpn", "Tunnel startup failed: " + error.getClass().getSimpleName());
            finish("Не удалось запустить VPN.", null);
        }
    }

    private void checkTunnel() {
        if (stopping) return;
        String stage = "маршрут Android";
        try {
            var manager = getSystemService(ConnectivityManager.class);
            Network vpn = null;
            for (int attempt = 0; attempt < 12 && !stopping; attempt++) {
                Network current = manager.getActiveNetwork();
                NetworkCapabilities capabilities = current == null ? null : manager.getNetworkCapabilities(current);
                if (capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpn = current;
                    break;
                }
                Thread.sleep(250);
            }
            if (vpn == null) {
                completeProbe("Android не направил приложение в VPN");
                return;
            }
            stage = "открытие HTTPS";
            var url = URI.create("https://1.1.1.1/cdn-cgi/trace").toURL();
            var connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            try {
                connection.setConnectTimeout(6500);
                connection.setReadTimeout(6500);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                stage = "ответ HTTPS";
                int response = connection.getResponseCode();
                if (response != HttpURLConnection.HTTP_OK) {
                    completeProbe("контрольный адрес вернул HTTP " + response);
                    return;
                }
                stage = "чтение ответа";
                try (var input = connection.getInputStream()) {
                    String trace = new String(input.readNBytes(4096), StandardCharsets.UTF_8);
                    if (!vpn.equals(manager.getActiveNetwork())) completeProbe("маршрут Android изменился во время проверки");
                    else if (trace.startsWith("ip=") || trace.contains("\nip=")) completeProbe(null);
                    else completeProbe("ответ контрольного адреса");
                }
            } finally {
                connection.disconnect();
            }
        } catch (Exception | LinkageError error) {
            completeProbe(stage + ", " + probeFailure(error));
        }
    }

    private static String probeFailure(Throwable error) {
        if (error instanceof LinkageError) return "ошибка библиотеки";
        String detail = String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
        if (detail.contains("timeout") || detail.contains("deadline")) return "ожидание ответа";
        if (detail.contains("x509") || detail.contains("certificate")) return "сертификат";
        if (detail.contains("tls") || detail.contains("handshake")) return "защищённое соединение";
        if (detail.contains("lookup") || detail.contains("dns")) return "поиск адреса";
        if (detail.contains("eof") || detail.contains("reset") || detail.contains("closed")) return "соединение закрыто";
        if (detail.contains("http ")) return "ответ контрольного адреса";
        if (detail.contains("network") || detail.contains("dial")) return "доступ к сети";
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof android.system.ErrnoException errno) {
                return error.getClass().getSimpleName() + " / " + android.system.OsConstants.errnoName(errno.errno);
            }
            cause = cause.getCause();
        }
        return error.getClass().getSimpleName();
    }

    private void onProbeTimeout() { completeProbe("ожидание ответа"); }

    private synchronized void completeProbe(String failure) {
        if (stopping || state.phase() != Phase.CONNECTING) return;
        main.removeCallbacks(probeTimeout);
        connectionMessage = failure == null ? "Подключено. Связь через VPN проверена."
            : "Туннель включён. Проверка связи не прошла (" + failure + ").";
        state = new State(Phase.CONNECTED, connectionMessage, state.balance());
        requests.scheduleWithFixedDelay(this::poll, 15, 15, TimeUnit.SECONDS);
    }

    private void setup() throws Exception {
        if (initialized) return;
        SetupOptions options = new SetupOptions();
        options.setBasePath(getFilesDir().getAbsolutePath());
        options.setWorkingPath(getNoBackupFilesDir().getAbsolutePath());
        options.setTempPath(getCacheDir().getAbsolutePath());
        options.setLogMaxLines(100);
        Libbox.setup(options);
        initialized = true;
    }

    private JSONObject access() throws Exception {
        TunnelPlatform current = platform;
        Network network = current == null ? null : current.physicalNetwork();
        if (current != null && network == null) throw new java.io.IOException("No underlying network");
        return AccountApi.call(preferences.getString("api", ""), "/v1/access", null,
            preferences.getString("token", null), network);
    }

    private void poll() {
        if (stopping) return;
        try {
            JSONObject access = access();
            String balance = AccountApi.balance(access);
            String value = access.getString("state");
            if (!"active".equals(value)) {
                finish("exhausted".equals(value) ? "Лимит исчерпан." : "Доступ к VPN временно недоступен.", balance);
            } else if (!renewsAt.equals(access.getString("renewsAt"))) {
                finish("Лимит обновился. Подключись снова.", balance);
            } else {
                updateConnected(connectionMessage, balance);
            }
        } catch (AccountApi.Failure error) {
            if (error.status == 401) {
                preferences.edit().remove("token").apply();
                finish(error.getMessage(), null);
            } else {
                updateConnected(connectionMessage + " Остаток не обновился.", state.balance());
            }
        } catch (Exception error) {
            updateConnected(connectionMessage + " Остаток не обновился.", state.balance());
        }
        if (!stopping && Instant.now().isAfter(Instant.parse(renewsAt))) {
            finish("Срок подключения истёк. Подключись снова.", null);
        }
    }

    private synchronized void updateConnected(String message, String balance) {
        if (!stopping) state = new State(Phase.CONNECTED, message, balance);
    }

    int establishTunnel(TunOptions options) throws Exception {
        Builder builder = new Builder().setSession(getString(R.string.app_name)).setMtu(options.getMTU()).setMetered(false);
        var v4 = options.getInet4Address();
        while (v4.hasNext()) {
            var address = v4.next();
            builder.addAddress(address.address(), address.prefix());
        }
        var v6 = options.getInet6Address();
        while (v6.hasNext()) {
            var address = v6.next();
            builder.addAddress(address.address(), address.prefix());
        }
        var dns = options.getDNSServerAddress();
        while (dns.hasNext()) builder.addDnsServer(dns.next());
        builder.addRoute("0.0.0.0", 0).addRoute("::", 0);

        int mode = preferences.getInt("mode", 1);
        boolean selectedOnly = mode == 0;
        Set<String> selected = mode == 2 ? Set.of() : preferences.getStringSet("apps", Set.of());
        if (selectedOnly) builder.addAllowedApplication(getPackageName());
        int included = 0;
        for (String packageName : selected) {
            if (getPackageName().equals(packageName)) continue;
            try {
                if (selectedOnly) {
                    builder.addAllowedApplication(packageName);
                    included++;
                } else builder.addDisallowedApplication(packageName);
            } catch (NameNotFoundException ignored) { }
        }
        if (selectedOnly && included == 0) throw new IllegalArgumentException("No installed apps were selected");
        if (stopping) throw new IllegalStateException("VPN is stopping");
        tunnel = builder.establish();
        if (tunnel == null) throw new IllegalStateException("VPN permission is missing");
        return tunnel.getFd();
    }

    static JSONObject config(JSONObject profile) throws Exception {
        var normalTls = AccountApi.json("server_name", "cloudflare-dns.com");
        var servers = new JSONArray()
            .put(AccountApi.json("type", "local", "tag", "bootstrap"))
            .put(AccountApi.json("type", "https", "tag", "tunnel-dns", "server", "1.1.1.1",
                "tls", normalTls, "detour", "vpn"));
        var inbound = AccountApi.json("type", "tun", "tag", "tun", "auto_route", true, "stack", "gvisor", "mtu", 1400,
            "address", new JSONArray().put("172.19.4.1/30").put("fd84:2026:120::1/126"));
        var transport = AccountApi.json("type", "ws", "path", profile.getString("wsPath"),
            "headers", AccountApi.json("Host", profile.getString("wsHost")));
        var outbound = AccountApi.json("type", "vless", "tag", "vpn", "domain_resolver", "bootstrap",
            "server", profile.getString("server"), "server_port", profile.getInt("port"),
            "uuid", profile.getString("uuid"), "transport", transport,
            "tls", AccountApi.json("enabled", true, "server_name", profile.getString("tlsName")));
        var rules = new JSONArray()
            .put(AccountApi.json("protocol", "dns", "action", "hijack-dns"))
            .put(AccountApi.json("port", 53, "action", "hijack-dns"));
        return AccountApi.json("log", AccountApi.json("level", "error"),
            "dns", AccountApi.json("servers", servers, "final", "tunnel-dns"),
            "inbounds", new JSONArray().put(inbound), "outbounds", new JSONArray().put(outbound),
            "route", AccountApi.json("rules", rules, "final", "vpn", "auto_detect_interface", true,
                "default_domain_resolver", "bootstrap"));
    }

    @Override public void onRevoke() { disconnect(); }

    void disconnect() {
        finish("Туннель отключён.", state.balance());
    }

    private synchronized void finish(String message, String balance) {
        if (stopping) return;
        stopping = true;
        state = new State(Phase.STOPPING, "Отключаю…", balance);
        main.removeCallbacks(probeTimeout);
        requests.shutdownNow();
        probeWorker.shutdownNow();
        core.execute(() -> {
            try {
                closeResources();
            } finally {
                main.post(() -> {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                    state = new State(Phase.IDLE, message, balance);
                });
            }
        });
        core.shutdown();
    }

    @Override public void onDestroy() {
        disconnect();
        super.onDestroy();
    }

    private void closeResources() {
        if (tunnel != null) {
            try { tunnel.close(); } catch (Exception ignored) { }
            tunnel = null;
        }
        if (engine != null) {
            try { engine.closeService(); } catch (Exception ignored) { }
            engine.close();
            engine = null;
        }
    }
}

