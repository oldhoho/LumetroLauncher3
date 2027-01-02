package ru.queuejw.lumetro.web;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import ru.queuejw.lumetro.components.freeform.util.ExternalLogger;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class BackendService extends Service {
    static final String CH = "codexweb";
    static final int NOTE_ID = 7;
    // codexd announces the token/PIN on its own stdout; nothing else parses it.
    private static final String PREFIX = "CXINFO ";

    private static volatile Process proc;
    private static volatile boolean starting;
    private static volatile Sink sink;
    private static final StringBuilder tail = new StringBuilder();
    private PowerManager.WakeLock wake;
    private static volatile DevicePump devicePump;

    /**
     * v8.02: 供 LiveMobileBridge 复用同一 per-boot launch key（X-CX-Key）。
     * 后端 route() 对所有 /api/ 请求强制鉴权，独立轮询桥必须带同一凭证。
     */
    public static String deviceLaunchKey() {
        DevicePump p = devicePump;
        return p == null ? "" : p.key();
    }
    // Android may reclaim the service at any time. Track whether the *user*
    // asked to stop so the supervisor can restart after an OS kill but stays
    // quiet after an explicit stop from the console.
    private static volatile boolean userStopped;
    private static volatile Thread guard;
    private static volatile long lastBootStart;

    interface Sink {
        void log(String line);
    }

    interface StateCb {
        void onState(String state);
    }

    static void setLogSink(Sink s) {
        sink = s;
        synchronized (tail) {
            if (s != null && tail.length() > 0) s.log(tail.toString());
        }
    }

    /** 供 UI 诊断：把后端内存日志 tail dump 到外部日志（无需 root）。 */
    static void dumpTailToExternal() {
        String snapshot;
        synchronized (tail) {
            snapshot = tail.toString();
        }
        if (snapshot == null || snapshot.isEmpty()) {
            ExternalLogger.INSTANCE.log("CodexWebTail", "(empty)");
            return;
        }
        // 只取最后 4000 字符，避免刷屏
        String s = snapshot.length() > 4000 ? snapshot.substring(snapshot.length() - 4000) : snapshot;
        ExternalLogger.INSTANCE.log("CodexWebTail", s);
    }

    static void log(String msg) {
        String line = redact(msg);
        synchronized (tail) {
            tail.append(line).append('\n');
            int cut = tail.length() - 30000;
            if (cut > 0) tail.delete(0, cut);
        }
        Sink s = sink;
        if (s != null) s.log(line);
        android.util.Log.i("CodexWeb", line);
        try { ExternalLogger.INSTANCE.log("CodexWeb", line); } catch (Throwable ignored) {}
    }

    // v8.42 P0-5: 补齐 cxkey / X-CX-Key / cx_lan cookie / launch_key / PIN 脱敏。
    private static final java.util.regex.Pattern SECRET = java.util.regex.Pattern.compile(
            "(?i)(sk-[A-Za-z0-9_\\-]{6,}|bearer\\s+[A-Za-z0-9._\\-]{6,}"
            + "|token[=:\\\" ]+[A-Za-z0-9_\\-]{12,}|cxkey=[A-Za-z0-9._\\-]{8,}"
            + "|x-cx-key:\\s*[A-Za-z0-9._\\-]{8,}|cx_lan=[A-Za-z0-9._\\-]{8,}"
            + "|launch_key[=:\\\" ]+[A-Za-z0-9._\\-]{8,}|pin[=:\\\" ]+[0-9]{4,6})");

    static String redact(String s) {
        return SECRET.matcher(s).replaceAll("***");
    }

    static File stateFile(Context ctx) {
        return new File(ctx.getFilesDir(), "state.json");
    }

    // Credentials survive an automatic backend restart. Without this every
    // self-heal rotated the token/PIN/launch-key, instantly invalidating the
    // open WebView session and any launcher URL the user had saved.
    static File credsFile(Context ctx) {
        return new File(ctx.getFilesDir(), "creds.json");
    }

    private static String field(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String[] readCreds(Context ctx) {
        try {
            File f = credsFile(ctx);
            if (!f.isFile()) return null;
            String s = readText(f);
            String token = field(s, "token"), pin = field(s, "pin"), key = field(s, "launch_key");
            if (token == null || token.length() < 16 || pin == null || pin.length() != 4
                    || key == null || key.length() < 16) return null;
            return new String[]{token, pin, key};
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void writeCreds(Context ctx, String token, String pin, String key) {
        try {
            writeText(credsFile(ctx), "{\"token\":\"" + token + "\",\"pin\":\"" + pin
                    + "\",\"launch_key\":\"" + key + "\"}");
        } catch (IOException ignored) {
        }
    }

    static void start(Context ctx) {
        userStopped = false;
        Intent i = new Intent(ctx, BackendService.class);
        // 实测 vivo A16 (API36)：startForegroundService() 后服务实例复用时会抛
        // ForegroundServiceDidNotStartInTimeException 杀掉整个进程。改用普通
        // startService —— 它没有 5 秒强约束；本服务在 onCreate/onStartCommand
        // 里主动 startForeground 提升为前台。从前台 Activity 调用 startService
        // 不受 Android 8+ 后台启动限制约束。
        try {
            ctx.startService(i);
        } catch (Throwable t) {
            log("[start] startService failed: " + t);
        }
    }

    static void stop(Context ctx) {
        userStopped = true;
        ctx.stopService(new Intent(ctx, BackendService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CH, "Codex Web", NotificationManager.IMPORTANCE_LOW));
        } catch (Throwable t) {
            log("[fg] createChannel failed: " + t);
        }
        ensureForeground();
        // 双保险：即使 startForeground 失败导致服务随后被系统终止、onStartCommand
        // 不再执行，也要在这里把后端 boot 拉起。
        maybeStartBoot();
    }

    /**
     * 必须在每个 startForegroundService() 之后、5 秒内调用一次 startForeground，
     * 否则系统抛 ForegroundServiceDidNotStartInTimeException 直接杀进程。
     * 服务实例被复用时（START_STICKY 重建对象仍在 / 第二次 start 命中已存在服务）
     * 只会走 onStartCommand、不会再走 onCreate，所以这里也要保底调用。
     * 任何异常都吞掉，绝不让 startForeground 崩掉与 Activity 共享的进程。
     */
    private void ensureForeground() {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // Android 16 (API36) 上 dataSync 被禁止（targetSdk34 未实现 onTimeout）。
                // Manifest 声明 specialUse，这里必须用 SPECIAL_USE 常量，否则类型不匹配。
                try {
                    startForeground(NOTE_ID, notification("正在启动"),
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    log("[fg] started (specialUse)");
                } catch (Throwable t1) {
                    log("[fg] specialUse failed: " + t1);
                }
            } else if (Build.VERSION.SDK_INT >= 29) {
                try {
                    startForeground(NOTE_ID, notification("正在启动"),
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                    log("[fg] started (dataSync)");
                } catch (Throwable t1) {
                    log("[fg] dataSync failed: " + t1);
                    try {
                        startForeground(NOTE_ID, notification("正在启动"));
                        log("[fg] started (plain fallback)");
                    } catch (Throwable t2) {
                        log("[fg] plain failed: " + t2);
                    }
                }
            } else {
                startForeground(NOTE_ID, notification("正在启动"));
                log("[fg] started (plain)");
            }
        } catch (Throwable t) {
            log("[fg] startForeground failed (swallowed): " + t);
        }
    }

    private Notification notification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, WebConsoleActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH)
                .setContentTitle("Codex Web :8123")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 关键：每次 startForegroundService() 都必须在 5 秒内 startForeground。
        // 服务实例复用时不会重走 onCreate，这里保底调用，防止
        // ForegroundServiceDidNotStartInTimeException 杀进程。
        ensureForeground();
        // A foreground service that returns NOT_STICKY is gone for good once
        // the OS reclaims it. STICKY asks the system to recreate us; the guard
        // below covers the case where the service survives but codexd dies.
        // A null intent means an OS-initiated restart: honour an explicit stop.
        if (intent == null && userStopped) return START_STICKY;
        maybeStartBoot();
        startGuard();
        return START_STICKY;
    }

    /**
     * 启动后端 boot 线程（starting 标志去重）。onCreate 与 onStartCommand 都会调用：
     * 实测 Android 16 上 startForeground 类型不匹配会导致服务在 onCreate 后被系统
     * 终止、onStartCommand 不再执行，此时必须靠 onCreate 里的这次调用把 boot 拉起。
     */
    private void maybeStartBoot() {
        log("[svc] maybeStartBoot called proc=" + (proc != null && proc.isAlive()) + " starting=" + starting);
        if (proc != null && proc.isAlive()) {
            log("[svc] skip: proc alive");
            return;
        }
        if (starting) {
            log("[svc] skip: already starting");
            return;
        }
        starting = true;
        lastBootStart = System.currentTimeMillis();
        log("[svc] maybeStartBoot → launching cx-boot");
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (wake == null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "codexweb:backend");
                wake.setReferenceCounted(false);
            }
            wake.acquire(10 * 60 * 1000L);
            PowerBaseline.get().markWake(this); // 耗电基线：记录 PARTIAL_WAKE_LOCK acquire
            new Thread(this::boot, "cx-boot").start();
        } catch (Throwable t) {
            starting = false;
            log("[svc] maybeStartBoot failed: " + t);
        }
    }

    /** Keep codexd alive even when the service itself is not recreated. */
    private void startGuard() {
        Thread g = guard;
        if (g != null && g.isAlive()) return;
        guard = new Thread(() -> {
            long nextWake = System.currentTimeMillis() + 60000;
            int guardTick = 0;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    break;
                }
                PowerBaseline.get().incGuardTick(); // 耗电基线：guard 每轮唤醒计数
                if (userStopped) continue;
                // Renew the wake lock periodically with a bounded timeout so a
                // leaked, never-released lock cannot pin the device awake.
                if (System.currentTimeMillis() >= nextWake) {
                    nextWake = System.currentTimeMillis() + 60000;
                    PowerManager.WakeLock wl = wake;
                    if (wl != null) {
                        try {
                            wl.acquire(2 * 60 * 1000L);
                            PowerBaseline.get().markWake(BackendService.this); // 耗电基线：续锁计数
                        } catch (Exception ignored) { }
                    }
                }
                Process p = proc;
                boolean alive = p != null && p.isAlive();
                // v8.42 P1-4: 进程存活时不再每轮新建 TCP 探测，改为每 4 轮（20s）
                // 保底探一次端口，把空闲 TCP 探测从 ~20 次/分降到 ~3 次/分。
                boolean serving = alive && (++guardTick % 4 != 0 || awaitPort(8123, 700));
                if (!starting && !serving) {
                    // Give an in-flight boot enough time before declaring it dead.
                    if (System.currentTimeMillis() - lastBootStart < 8000) continue;
                    log("[guard] backend down (alive=" + alive + "), restarting");
                    if (p != null) {
                        // v6.42: destroy() only signals the proot parent; the codexd
                        // child it exec'd can survive and keep 8123 bound, so the
                        // next bind() fails with EADDRINUSE -> exit(1) -> guard loop.
                        // Force-kill the parent, then wait for the port to actually
                        // free before booting a replacement.
                        try { p.destroyForcibly(); } catch (Exception ignored) { }
                    }
                    boolean freed = waitPortFree(8123, 6000);
                    log("[guard] port 8123 " + (freed ? "free, restarting" : "still busy, restarting anyway"));
                    DevicePump.stop();
                    stateFile(this).delete();
                    starting = true;
                    lastBootStart = System.currentTimeMillis();
                    new Thread(this::boot, "cx-boot-guard").start();
                }
            }
        }, "cx-guard");
        guard.setDaemon(true);
        guard.start();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        Thread g = guard;
        if (g != null) { g.interrupt(); guard = null; }
        Process p = proc;
        if (p != null) {
            p.destroy();
            try {
                p.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        proc = null;
        starting = false;
        DevicePump.stop();
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    private void phase(String s) {
        getSystemService(NotificationManager.class).notify(NOTE_ID, notification(s));
        log("[boot] " + s);
    }

    private static String randomToken() {
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    private void boot() {
        String token;
        String pin;
        String launchKey;
        Process mine = null;
        log("[boot] thread started");
        try {
            long bootStart = System.currentTimeMillis();
            File files = getFilesDir();
            // The UI and codexd.py are small and independent of the rootfs, so
            // they are copied fresh on every start. That lets a payload pushed
            // through the dev channel take effect after a plain restart.
            log("[boot] payload ensure begin (first launch may take 1-3 min)");
            File ro = new File(RuntimePayload.ensure(this));
            long ensureMs = System.currentTimeMillis() - bootStart;
            log("[boot] payload ensure done " + ensureMs + "ms");
            BackendService.log("[boot] ensure " + ensureMs + "ms ro=" + ro.getAbsolutePath()
                    + " list=" + java.util.Arrays.toString(ro.listFiles()));
            File web = new File(files, "codexweb");
            File ui = new File(web, "ui");
            ui.mkdirs();
            RuntimePayload.writeExecutable(new File(web, "launch.sh"),
                    RuntimePayload.readText(RuntimePayload.member(this, "codexweb/launch.sh")));
            copyText(RuntimePayload.member(this, "codexweb/codexd.py"), new File(web, "codexd.py"));
            // The payload VERSION marker lives in files/payload, which is not
            // bound into proot. Mirror it next to codexd.py so /codexweb can
            // read the real build number (diagnostics export showed blank).
            copyText(RuntimePayload.member(this, "VERSION"), new File(web, ".payload-version"));
            copyText(RuntimePayload.member(this, "codexweb/ui/index.html"), new File(ui, "index.html"));
            // Offline tool jars (apktool / jadx): optional. When the merged
            // payload omits them, skip quietly so a missing jar never aborts
            // backend boot -- jars are only used by on-demand reverse-tooling
            // steps, not by codexd startup.
            File tools = new File(web, "tools");
            tools.mkdirs();
            copyOptional("codexweb/tools/apktool.jar", new File(tools, "apktool.jar"));
            copyOptional("codexweb/tools/jadx.jar", new File(tools, "jadx.jar"));
            File rootfs = new File(files, RuntimePayload.ROOTFS_DIR);
            File home = new File(files, "home");
            File data = new File(files, "data");
            File run = new File(files, "run");
            File tmp = new File(files, "tmp");
            home.mkdirs();
            data.mkdirs();
            run.mkdirs();
            tmp.mkdirs();
            // Android 10+ (W^X) 禁止 exec app 私有目录里“app 自己写入”的 ELF：
            // canExecute() 仍为 true，但内核 execve 返回 EACCES（vivo A16 实测）。
            // nativeLibraryDir 是系统安装期提取的、被 SELinux 豁免，可正常 exec。
            // 因此优先用 jniLibs 打进来的 libproot.so/libcxloader.so，回退到私有目录。
            String nativeDir = getApplicationInfo().nativeLibraryDir;
            File nativeProot = new File(nativeDir, "libproot.so");
            File nativeLoader = new File(nativeDir, "libcxloader.so");
            File prootExe = (nativeProot.exists() && nativeProot.length() > 0)
                    ? nativeProot : new File(run, "proot");
            File loader = (nativeLoader.exists() && nativeLoader.length() > 0)
                    ? nativeLoader : new File(run, "loader");
            // 只有回退到私有目录时才需要 copy 并 chmod；native 路径由系统装好。
            if (prootExe.getParentFile().equals(run)) {
                copyIfMissing(RuntimePayload.member(this, "bin/proot"), prootExe);
            }
            if (loader.getParentFile().equals(run)) {
                copyIfMissing(RuntimePayload.member(this, "bin/loader"), loader);
            }
            log("[boot] proot=" + prootExe.getAbsolutePath()
                    + " native=" + prootExe.getParentFile().equals(nativeDir)
                    + " canExec=" + prootExe.canExecute() + " len=" + prootExe.length());
            log("[boot] loader=" + loader.getAbsolutePath()
                    + " native=" + loader.getParentFile().equals(nativeDir)
                    + " canExec=" + loader.canExecute() + " len=" + loader.length());
            if (!loader.canRead() || loader.length() == 0) {
                throw new IOException("loader 不可读 " + loader);
            }

            phase("准备 rootfs");
            Rootfs.prepare(this, rootfs, RuntimePayload.member(this, "rootfs.gztar"));
            // v8.111: 可选外置 Codex CLI 扩展包（不集成进 APK）；无包时静默跳过，
            // 直连 chat/secretary/device/custom(direct) 与米粒朗读完全不受影响。
            CodexCliExtension.ensureOnBoot(this);

            // Drop any stale ready-state from a previous run so the UI cannot
            // open a page with an already-consumed token during restart.
            stateFile(this).delete();

            phase("启动 proot");
            // Reuse credentials across self-heals so an open WebView session and
            // any saved launcher URL keep working. New ones only on first boot.
            String[] saved = readCreds(this);
            if (saved == null) {
                token = randomToken();
                launchKey = randomToken();
                pin = String.format(Locale.US, "%04d", new java.security.SecureRandom().nextInt(10000));
                log("[boot] generated new credentials");
            } else {
                token = saved[0];
                pin = saved[1];
                launchKey = saved[2];
                log("[boot] reused saved credentials across restart");
            }
            writeCreds(this, token, pin, launchKey);
            List<String> argv = new ArrayList<>();
            argv.add(prootExe.getAbsolutePath());
            // v122 (port from Cinder/Airplane Mode Code): SELinux denies hard links inside
            // app-private storage. proot emulates them with symlinks instead, like Termux's
            // proot-distro. Without this, `apk add` fails when committing its database
            // (apk uses a hard link), and git/npm hit the same wall. Safe no-op on builds
            // where the kernel allows hard links.
            argv.add("--link2symlink");
            argv.add("-0");
            argv.add("-r");
            argv.add(rootfs.getAbsolutePath());
            argv.add("-w");
            argv.add("/root");
            argv.add("-b");
            argv.add("/proc");
            argv.add("-b");
            argv.add("/sys");
            argv.add("-b");
            argv.add("/dev");
            argv.add("-b");
            argv.add("/sdcard");
            argv.add("-b");
            argv.add(web.getAbsolutePath() + ":/codexweb");
            argv.add("-b");
            argv.add(home.getAbsolutePath() + ":/root/codex-web");
            argv.add("/bin/sh");
            argv.add("/codexweb/launch.sh");

            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.environment().put("HOME", "/root");
            pb.environment().put("PATH", "/usr/local/bin:/usr/bin:/bin");
            pb.environment().put("TERM", "dumb");
            pb.environment().put("LANG", "C.UTF-8");
            pb.environment().put("CX_PORT", "8123");
            pb.environment().put("CX_BIND", "0.0.0.0");
            pb.environment().put("PROOT_NO_SECCOMP", "1");
            pb.environment().put("PROOT_TMP_DIR", tmp.getAbsolutePath());
            pb.environment().put("PROOT_LOADER", loader.getAbsolutePath());
            pb.environment().put("CX_TOKEN", token);
            pb.environment().put("CX_PIN", pin);
            // Long-lived for this boot: launchers that cannot enter the PIN can
            // open a URL carrying cxkey. Rotates on every restart.
            pb.environment().put("CX_LAUNCH_KEY", launchKey);
            pb.environment().put("CX_LAN_IP", lanIp());
            pb.redirectErrorStream(true);
            proc = pb.start();
            mine = proc;
            log("[boot] proot 已启动");
            pump(proc.getInputStream(), token, pin, launchKey);
            int code = proc.waitFor();
            phase("后端已退出 (" + code + ")");
        } catch (Exception ex) {
            log("boot failed: " + ex);
            phase("启动失败: " + ex.getMessage());
        } finally {
            // The guard may already have launched a replacement while this
            // waitFor() was unwinding; never wipe the new process's state.
            if (mine != null && proc == mine) {
                starting = false;
                proc = null;
            }
        }
    }

    /**
     * Byte copy: source files may be binary or larger than any text buffer.
     * v112 fix: size-only comparison let .payload-version stay stuck at "104"
     * forever ("104" and "111" are both 3 bytes), so diagnostics and every
     * same-length edit never refreshed. Compare actual bytes for small files
     * (VERSION, codexd.py, index.html, launch.sh); keep the cheap size check
     * for the 15M/77M tool jars, whose contents don't change between builds.
     */
    private static final long CONTENT_CMP_LIMIT = 4L * 1024 * 1024;
    /** Copy a payload asset only when present; optional reverse-tool jars may
     *  be absent from a merged payload and must never abort backend boot. */
    private void copyOptional(String asset, File dst) {
        try {
            File src = RuntimePayload.member(this, asset);
            if (src != null && src.isFile()) copyText(src, dst);
            else log("[boot] optional payload missing: " + asset);
        } catch (Throwable t) {
            log("[boot] optional payload skipped: " + asset + " (" + t.getMessage() + ")");
        }
    }

    private static void copyText(File src, File dst) throws IOException {
        if (dst.isFile()) {
            if (src.length() != dst.length()) {
                RuntimePayload.copyFile(src, dst);
                return;
            }
            if (src.length() <= CONTENT_CMP_LIMIT && sameContent(src, dst)) return;
            if (src.length() > CONTENT_CMP_LIMIT) return;  // big jar: size is enough
        }
        RuntimePayload.copyFile(src, dst);
    }

    /** Streamed byte-for-byte compare; stops at the first difference. */
    private static boolean sameContent(File a, File b) throws IOException {
        try (java.io.InputStream x = new java.io.FileInputStream(a);
             java.io.InputStream y = new java.io.FileInputStream(b)) {
            byte[] bx = new byte[16384], by = new byte[16384];
            int nx, ny;
            while ((nx = x.read(bx)) >= 0) {
                int off = 0;
                while (off < nx) {
                    ny = y.read(by, off, nx - off);
                    if (ny < 0) return false;
                    off += ny;
                }
                for (int i = 0; i < nx; i++) if (bx[i] != by[i]) return false;
            }
            return y.read() < 0;
        }
    }

    private static void copyIfMissing(File src, File dst) throws IOException {
        if (!(dst.isFile() && dst.length() == src.length() && dst.canRead())) {
            RuntimePayload.copyFile(src, dst);
        }
        // 必须确保可执行位真正生效：实测 vivo A16 上 setExecutable 可能静默失败，
        // 导致 exec 报 error=13 Permission denied。多级兜底 + 诊断日志。
        boolean ok = dst.setExecutable(true, false);
        if (!ok || !dst.canExecute()) {
            log("[perm] setExecutable failed for " + dst.getName()
                    + " ok=" + ok + " canExecute=" + dst.canExecute());
            try {
                Process p = new ProcessBuilder("/system/bin/chmod", "0755", dst.getAbsolutePath())
                        .redirectErrorStream(true).start();
                int code = p.waitFor();
                log("[perm] chmod " + dst.getName() + " exit=" + code);
            } catch (Throwable t) {
                log("[perm] chmod failed: " + t);
            }
        }
        log("[perm] " + dst.getName() + " len=" + dst.length()
                + " canExecute=" + dst.canExecute() + " path=" + dst.getAbsolutePath());
    }

    private void pump(InputStream in, String token, String pin, String launchKey) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        boolean ready = false;
        while ((line = r.readLine()) != null) {
            if (!ready && line.startsWith(PREFIX)) {
                ready = true;
                // codexd prints this only after the listen socket is bound. Confirm
                // with a raw TCP connect (no HTTP request, so the one-shot token is
                // not consumed) before telling the UI it can open the page.
                if (awaitPort(8123, 8000)) {
                    String state = "{\"port\":8123,\"token\":\"" + token + "\",\"pin\":\"" + pin
                            + "\",\"launch_key\":\"" + launchKey
                            + "\",\"lan\":\"http://" + lanIp() + ":8123/\"}";
                    try {
                        writeText(stateFile(this), state);
                        getSystemService(NotificationManager.class)
                                .notify(NOTE_ID, notification("运行中 · PIN " + pin));
                        log("[boot] ready (port confirmed)");
                    } catch (IOException ex) {
                        log("state write failed: " + ex);
                    }
                    // Start the AI device-control bridge poller (loopback only).
                    DevicePump.start(this, launchKey);
                } else {
                    log("[boot] port 8123 did not accept connections");
                }
                continue;
            }
            log(" | " + line);
        }
    }

    /** Poll until a loopback TCP port is FREE (nothing listening) or timeout.
     *  Used before a guard restart so a stale codexd child cannot hold 8123 and
     *  make the replacement bind() fail with EADDRINUSE. */
    private static boolean waitPortFree(int port, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            java.net.Socket s = new java.net.Socket();
            try {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 300);
                // Still someone listening -- wait and retry.
            } catch (IOException free) {
                return true;  // connection refused => port is free
            } finally {
                try { s.close(); } catch (IOException ignored) { }
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** Poll a loopback TCP port until it accepts a connection or timeout. */
    private static boolean awaitPort(int port, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            java.net.Socket s = new java.net.Socket();
            try {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 400);
                return true;
            } catch (IOException ignored) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            } finally {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }
        return false;
    }

    static String lanIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName();
                if (!n.startsWith("wlan") && !n.startsWith("eth")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    static String buildUrl(String state) {
        String k = extract(state, "launch_key");
        if (k != null) return "http://127.0.0.1:8123/?cxkey=" + k;
        String t = extract(state, "token");
        return t == null ? null : "http://127.0.0.1:8123/?token=" + t;
    }

    static void readState(File state, StateCb cb) {
        String text = "";
        if (state.isFile()) {
            try (InputStream in = new FileInputStream(state)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[2048];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                text = bo.toString("UTF-8");
            } catch (IOException ignored) {
            }
        }
        cb.onState(text);
    }

    static String extract(String json, String key) {
        if (json == null) return null;
        String k = "\"" + key + "\":\"";
        int i = json.indexOf(k);
        if (i < 0) return null;
        int s = i + k.length();
        int e = json.indexOf('"', s);
        return e < 0 ? null : json.substring(s, e);
    }

    static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static void writeText(File f, String text) throws IOException {
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Background poller for the AI device-control bridge. The AI shell lives
     * in proot and cannot touch the host Android shell; instead it drops a
     * whitelisted action into the local backend, which this thread executes
     * through Shizuku (PhoneControlBridge) and writes the result back.
     * Loopback only, authenticated with the per-boot launch key.
     */
    private static final class DevicePump {
        private static final String TAG = "CXDevice";
        private final android.content.Context ctx;
        private final String key;
        private volatile boolean running = true;
        private Thread thread;

        private DevicePump(android.content.Context ctx, String key) {
            this.ctx = ctx.getApplicationContext();
            this.key = key == null ? "" : key;
        }

        private String key() {
            return key;
        }

        static synchronized void start(android.content.Context ctx, String key) {
            if (devicePump != null) return;
            devicePump = new DevicePump(ctx, key);
            devicePump.thread = new Thread(devicePump::loop, "cx-device");
            devicePump.thread.setDaemon(true);
            devicePump.thread.start();
            android.util.Log.i(TAG, "device pump started");
        }

        static synchronized void stop() {
            DevicePump p = devicePump;
            if (p == null) return;
            p.running = false;
            devicePump = null;
            // v8.42 P1-3: 中断 sleep/post 中的旧 pump，防止后端自愈重启时双 pump
            // 争抢同一 /api/device/poll 任务导致重复执行设备动作。
            Thread t = p.thread;
            if (t != null) t.interrupt();
        }

        private void loop() {
            // v6.54: 自适应退避省电。基线实测 device/poll 219 次/分几乎全是空闲空转
            // （每次都是一次 HTTP 往返 + JSON 解析，唤醒 CPU/proot 后端）。改为：
            //   有任务 -> 立即 250ms + continue 连查（视觉闭环响应零变化）；
            //   拿到任务后 15s 活跃窗口内保持 250ms（闭环逐动作提交，手感零影响）；
            //   超窗口且持续空 poll -> 250/500/1000ms 逐步退避，上限 1000ms。
            // 最坏情况：久置后新任务首步最多等 1s 拾取，之后立即恢复 250ms 连查。
            // 纯原生改动，不碰 codexd.py/后端提示词/缓存前缀/五符号红线。
            final long FAST_MS = 250;
            final long IDLE_MAX_MS = 1000;       // 空闲上限：219 -> 约 60 次/分，省 73%
            final long ACTIVE_WINDOW_MS = 15000; // 拿到任务后 15s 内保持快轮询，闭环手感零影响
            long gap = FAST_MS;
            long lastTaskMs = System.currentTimeMillis();
            while (running) {
                boolean gotTask = false;
                try {
                    PowerBaseline.get().incDevicePoll(); // 耗电基线：device/poll 轮询计数
                    String resp = post("/api/device/poll", "{}");
                    if (resp != null) {
                        org.json.JSONObject jo = new org.json.JSONObject(resp);
                        Object taskObj = jo.opt("task");
                        if (taskObj instanceof org.json.JSONObject) {
                            gotTask = true;
                            org.json.JSONObject task = (org.json.JSONObject) taskObj;
                            String id = task.optString("id", "");
                            String action = task.optString("action", "");
                            String arg = task.optString("arg", "");
                            if (!id.isEmpty()) {
                                // v8.42 P1-3: 执行前二次校验仍为当前 pump 实例，
                                // 旧 pump 被 stop() 后绝不执行/回传旧任务。
                                if (!running || devicePump != this) break;
                                String resultJson = DeviceBridge.execute(ctx, action, arg);
                                org.json.JSONObject result;
                                try {
                                    result = new org.json.JSONObject(resultJson);
                                } catch (Throwable malformed) {
                                    result = new org.json.JSONObject();
                                    try {
                                        result.put("ok", false);
                                        result.put("error", "执行结果解析失败");
                                    } catch (Throwable ignored) {}
                                }
                                org.json.JSONObject done = new org.json.JSONObject();
                                try {
                                    done.put("id", id);
                                    done.put("result", result);
                                } catch (Throwable ignored) {}
                                post("/api/device/finish", done.toString());
                            }
                            gap = FAST_MS; // 有任务立即恢复快轮询
                            lastTaskMs = System.currentTimeMillis();
                            continue; // immediately look for the next task
                        }
                    }
                } catch (Throwable t) {
                    // backend not up yet / transient: back off quietly
                }
                // 空 poll：活跃窗口内保持快轮询（闭环逐动作提交，手感零影响）；
                // 超出窗口才逐步退避到上限放置省电。拿到过任务已在上方重置。
                if (!gotTask) {
                    if (System.currentTimeMillis() - lastTaskMs < ACTIVE_WINDOW_MS) {
                        gap = FAST_MS;
                    } else if (gap < IDLE_MAX_MS) {
                        gap = Math.min(IDLE_MAX_MS, gap * 2);
                    }
                }
                try {
                    Thread.sleep(gap);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        /** POST JSON to the loopback backend with the launch key; return body. */
        private String post(String path, String body) {
            java.net.HttpURLConnection c = null;
            try {
                java.net.URL u = new java.net.URL("http://127.0.0.1:8123" + path);
                c = (java.net.HttpURLConnection) u.openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(1200);
                c.setReadTimeout(3000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("X-CX-Key", key);
                c.setRequestProperty("Connection", "close");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = c.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (in == null) return null;
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                in.close();
                return bo.toString("UTF-8");
            } catch (Throwable t) {
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }
}
