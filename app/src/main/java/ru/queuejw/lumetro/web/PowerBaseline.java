package ru.queuejw.lumetro.web;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 耗电基线采集器（纯本地、零 token、不碰 system 前缀与五符号红线）。
 *
 * 量化三类数据，供耗电优化前后对比：
 *  1) 电量下降速率 %/小时 —— BatteryManager 电量 + 墙钟时间；基线起点落 SharedPreferences。
 *  2) 进程 CPU 占用率 —— 读 /proc/self/stat 的 utime+stime（jiffies，CLK_TCK=100）。
 *  3) PARTIAL_WAKE_LOCK 持有跨度 + 各轮询源次数 —— 内存原子计数。
 *
 * 设计红线：打点只改内存原子变量、零磁盘 IO，采集本身绝不变成新的耗电大户；
 * 只在 reset/snapshot 时读写一次 SP。进程重启内存计数清零，报告里已标注"自本进程"。
 */
public final class PowerBaseline {
    private static final String SP = "cx_power_baseline";
    private static final String K_START_WALL = "start_wall";
    private static final String K_START_LEVEL_X100 = "start_level_x100";
    private static final String K_START_JIFFIES = "start_jiffies";
    private static final String K_START_PLUGGED = "start_plugged";
    private static final long CLK_TCK = 100L; // Android 全线 100Hz

    // 进程起点（类加载≈进程启动），用于算轮询频率，不受基线重置影响。
    private static final long PROC_START = System.currentTimeMillis();

    private static final PowerBaseline I = new PowerBaseline();
    public static PowerBaseline get() { return I; }

    // 内存计数：零 IO 打点。
    public final AtomicLong wakeAcquireCount = new AtomicLong();
    public final AtomicLong wakeFirstAcqWall = new AtomicLong(-1);
    public final AtomicLong devicePollCount = new AtomicLong();
    public final AtomicLong guardTickCount = new AtomicLong();
    public final AtomicLong imeTickCount = new AtomicLong();

    private SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    /** 建立/重置基线。装上后先调用一次（或首次 acquire 自动建立），报告从此刻算起。 */
    public void reset(Context c) {
        int[] batt = battery(c);
        SharedPreferences.Editor e = sp(c).edit();
        e.putLong(K_START_WALL, System.currentTimeMillis());
        e.putInt(K_START_LEVEL_X100, batt[0] < 0 ? -1 : batt[0] * 100);
        e.putLong(K_START_JIFFIES, cpuJiffies());
        e.putInt(K_START_PLUGGED, batt[1]);
        e.apply();
        wakeAcquireCount.set(0);
        wakeFirstAcqWall.set(-1);
        devicePollCount.set(0);
        guardTickCount.set(0);
        imeTickCount.set(0);
    }

    private void ensureStart(Context c) {
        if (sp(c).getLong(K_START_WALL, 0) == 0) reset(c);
    }

    // ---------------- 打点（纯内存、零 IO） ----------------
    /** 每次 PARTIAL_WAKE_LOCK acquire（含 guard 续锁）调用；首次自动建立基线。 */
    public void markWake(Context c) {
        ensureStart(c);
        wakeAcquireCount.incrementAndGet();
        wakeFirstAcqWall.compareAndSet(-1, System.currentTimeMillis());
    }
    public void incDevicePoll() { devicePollCount.incrementAndGet(); }
    public void incGuardTick() { guardTickCount.incrementAndGet(); }
    public void incImeTick() { imeTickCount.incrementAndGet(); }

    // ---------------- 读取 ----------------
    /** {电量百分比 0-100 或 -1, plugged 位掩码} */
    private static int[] battery(Context c) {
        try {
            Intent i = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return new int[]{-1, 0};
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int pct = (level >= 0 && scale > 0) ? Math.round(level * 100f / scale) : -1;
            int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            return new int[]{pct, plugged};
        } catch (Throwable t) {
            return new int[]{-1, 0};
        }
    }

    /** /proc/self/stat 的 utime+stime（jiffies）；失败返回 -1。 */
    private static long cpuJiffies() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/self/stat"));
            String s = r.readLine();
            if (s == null) return -1;
            int p = s.lastIndexOf(')');
            if (p < 0) return -1;
            // 去掉 "pid (comm) " 后：f[0]=state(字段3) … f[11]=utime(字段14) f[12]=stime(字段15)
            String[] f = s.substring(p + 2).trim().split("\\s+");
            return Long.parseLong(f[11]) + Long.parseLong(f[12]);
        } catch (Throwable t) {
            return -1;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
    }

    /** 返回可读报告文本（供反馈包与 JS 实时查看）。 */
    public String snapshot(Context c) {
        ensureStart(c);
        SharedPreferences s = sp(c);
        long startWall = s.getLong(K_START_WALL, System.currentTimeMillis());
        long startJiff = s.getLong(K_START_JIFFIES, -1);
        int startLevelX100 = s.getInt(K_START_LEVEL_X100, -1);
        int startPlugged = s.getInt(K_START_PLUGGED, 0);
        long nowWall = System.currentTimeMillis();
        long elapsedMs = Math.max(1, nowWall - startWall);

        int[] batt = battery(c);
        int level = batt[0], plugged = batt[1];
        long jiff = cpuJiffies();

        StringBuilder b = new StringBuilder();
        b.append("观测时长：").append(fmtDur(elapsedMs))
         .append("（基线起点 ").append(fmtClock(startWall)).append("）\n");

        b.append("电量：").append(fmtPct(startLevelX100)).append(" → ").append(fmtPct(level < 0 ? -1 : level * 100));
        if (plugged != 0) {
            b.append("（当前充电中 PLUGGED=").append(plugged).append("，放电速率不计）\n");
        } else if (startLevelX100 >= 0 && level >= 0 && startPlugged == 0) {
            double dPct = (startLevelX100 - level * 100) / 100.0;
            double rate = dPct / (elapsedMs / 3600000.0);
            b.append(" → 下降 ").append(f2(dPct)).append("%，约 ").append(f2(rate)).append(" %/小时\n");
        } else {
            b.append("（起点/当前电量无效或起点在充电，无法算放电速率）\n");
        }

        if (jiff >= 0 && startJiff >= 0) {
            long cpuMs = (jiff - startJiff) * (1000 / CLK_TCK);
            double cpuPct = cpuMs * 100.0 / elapsedMs;
            b.append("进程CPU：").append(f2(cpuMs / 1000.0)).append("s 活跃，")
             .append(f2(cpuPct)).append("% 占用（/proc/self/stat utime+stime，CLK_TCK=100）\n");
        } else {
            b.append("进程CPU：读取失败\n");
        }

        long wacq = wakeAcquireCount.get();
        long wfirst = wakeFirstAcqWall.get();
        b.append("PARTIAL_WAKE_LOCK：acquire ").append(wacq).append(" 次，");
        if (wfirst > 0) {
            b.append("持锁跨度 ").append(fmtDur(Math.max(0, nowWall - wfirst)))
             .append("（guard 每 60s 续 2min，重叠持有≈全程）\n");
        } else {
            b.append("本进程未 acquire\n");
        }

        long procMs = Math.max(1, nowWall - PROC_START);
        b.append("轮询（自本进程 ").append(fmtDur(procMs)).append("）：device/poll ")
         .append(devicePollCount.get()).append(" 次 ≈ ").append(f0(devicePollCount.get() / (procMs / 60000.0)))
         .append(" 次/分；guard ").append(guardTickCount.get())
         .append(" 次；ime ").append(imeTickCount.get()).append(" 次\n");
        b.append("提示：拔电静置、不碰屏幕时导出的窗口最可信；CPU占用率与持锁跨度是优化前后对比主指标。\n");
        return b.toString();
    }

    private static String f2(double v) { return String.format(Locale.CHINA, "%.1f", v); }
    private static String f0(double v) { return String.format(Locale.CHINA, "%.0f", v); }
    private static String fmtPct(int x100) {
        return x100 < 0 ? "?" : String.format(Locale.CHINA, "%.0f%%", x100 / 100.0);
    }
    private static String fmtDur(long ms) {
        long h = ms / 3600000, m = (ms % 3600000) / 60000, s = (ms % 60000) / 1000;
        return (h > 0 ? h + "h" : "") + m + "m" + s + "s";
    }
    private static String fmtClock(long wall) {
        return new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new java.util.Date(wall));
    }
}
