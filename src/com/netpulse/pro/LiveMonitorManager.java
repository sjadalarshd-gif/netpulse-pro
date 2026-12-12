package com.netpulse.pro;

import android.net.TrafficStats;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class LiveMonitorManager {
    public interface TickListener {
        void onLiveTick(JSONObject tick);
        void onAutoTestTriggered();
    }

    private final SpeedDbHelper db;
    private final NetworkInspector inspector;
    private final SpeedTestEngine engine;
    private final TickListener tickListener;
    private final SpeedTestEngine.Listener autoTestListener;

    private ScheduledExecutorService scheduler;
    private long lastRxBytes = -1;
    private long lastTxBytes = -1;
    private long lastSampleNs = 0;

    private volatile boolean continuousLogEnabled = true;
    private volatile int logIntervalSec = 15;
    private volatile int autoTestMinutes = 0;
    private volatile String autoTestMode = "quick";
    private volatile boolean probePingInMonitor = false;

    private long sessionRxBytes = 0;
    private long sessionTxBytes = 0;
    private double peakRxMbps = 0;
    private double peakTxMbps = 0;
    private int ticksSinceLog = 0;
    private int ticksUntilAutoTest = 0;
    private double lastPingMs = -1;
    private double windowRxMax = 0;
    private double windowTxMax = 0;

    public LiveMonitorManager(
        SpeedDbHelper db,
        NetworkInspector inspector,
        SpeedTestEngine engine,
        TickListener tickListener,
        SpeedTestEngine.Listener autoTestListener
    ) {
        this.db = db;
        this.inspector = inspector;
        this.engine = engine;
        this.tickListener = tickListener;
        this.autoTestListener = autoTestListener;
    }

    public synchronized void start() {
        if (scheduler != null && !scheduler.isShutdown()) return;
        lastRxBytes = TrafficStats.getTotalRxBytes();
        lastTxBytes = TrafficStats.getTotalTxBytes();
        lastSampleNs = System.nanoTime();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 1000L, 1000L, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    public synchronized void configure(boolean logEnabled, int logInterval, int autoMinutes, String autoMode, boolean pingEnabled) {
        this.continuousLogEnabled = logEnabled;
        this.logIntervalSec = Math.max(5, Math.min(300, logInterval));
        this.autoTestMode = ("full".equalsIgnoreCase(autoMode)) ? "full" : "quick";
        this.probePingInMonitor = pingEnabled;
        if (this.autoTestMinutes != autoMinutes) {
            this.autoTestMinutes = Math.max(0, autoMinutes);
            this.ticksUntilAutoTest = this.autoTestMinutes * 60;
        }
    }

    public synchronized void resetSessionCounters() {
        sessionRxBytes = 0;
        sessionTxBytes = 0;
        peakRxMbps = 0;
        peakTxMbps = 0;
    }

    public JSONObject getStateJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("continuousLogEnabled", continuousLogEnabled);
            o.put("logIntervalSec", logIntervalSec);
            o.put("autoTestMinutes", autoTestMinutes);
            o.put("autoTestMode", autoTestMode);
            o.put("probePingInMonitor", probePingInMonitor);
            o.put("secondsToNextAutoTest", autoTestMinutes > 0 ? ticksUntilAutoTest : 0);
            o.put("sessionRxMb", round2(sessionRxBytes / (1024.0 * 1024.0)));
            o.put("sessionTxMb", round2(sessionTxBytes / (1024.0 * 1024.0)));
            o.put("peakRxMbps", round2(peakRxMbps));
            o.put("peakTxMbps", round2(peakTxMbps));
        } catch (Exception ignored) {
        }
        return o;
    }

    private void tick() {
        try {
            long nowNs = System.nanoTime();
            long curRx = TrafficStats.getTotalRxBytes();
            long curTx = TrafficStats.getTotalTxBytes();

            double dtSec = (nowNs - lastSampleNs) / 1e9;
            double rxMbps = 0;
            double txMbps = 0;

            if (lastRxBytes >= 0 && curRx >= lastRxBytes && curTx >= lastTxBytes && dtSec > 0.2) {
                long dRx = curRx - lastRxBytes;
                long dTx = curTx - lastTxBytes;
                sessionRxBytes += dRx;
                sessionTxBytes += dTx;
                rxMbps = (dRx * 8.0) / (dtSec * 1e6);
                txMbps = (dTx * 8.0) / (dtSec * 1e6);
            }

            lastRxBytes = curRx;
            lastTxBytes = curTx;
            lastSampleNs = nowNs;

            if (rxMbps > peakRxMbps) peakRxMbps = rxMbps;
            if (txMbps > peakTxMbps) peakTxMbps = txMbps;
            if (rxMbps > windowRxMax) windowRxMax = rxMbps;
            if (txMbps > windowTxMax) windowTxMax = txMbps;

            ticksSinceLog++;

            if (continuousLogEnabled && ticksSinceLog >= logIntervalSec) {
                ticksSinceLog = 0;
                JSONObject net = inspector.inspect(false);
                if (probePingInMonitor && net.optBoolean("connected", false) && !engine.isRunning()) {
                    double p = engine.quickLatencyProbe();
                    if (p >= 0) lastPingMs = Math.round(p * 10.0) / 10.0;
                }
                db.insertLiveSample(
                    System.currentTimeMillis(),
                    round2(windowRxMax),
                    round2(windowTxMax),
                    lastPingMs,
                    net.optString("connType", ""),
                    net.optInt("signalDbm", 0)
                );
                windowRxMax = 0;
                windowTxMax = 0;
            }

            if (autoTestMinutes > 0) {
                if (ticksUntilAutoTest <= 0) {
                    ticksUntilAutoTest = autoTestMinutes * 60;
                    if (!engine.isRunning()) {
                        if (tickListener != null) tickListener.onAutoTestTriggered();
                        engine.start(autoTestMode, "auto", autoTestListener);
                    }
                } else {
                    ticksUntilAutoTest--;
                }
            }

            if (tickListener != null) {
                JSONObject payload = new JSONObject();
                payload.put("timestamp", System.currentTimeMillis());
                payload.put("rxMbps", round2(rxMbps));
                payload.put("txMbps", round2(txMbps));
                payload.put("sessionRxMb", round2(sessionRxBytes / (1024.0 * 1024.0)));
                payload.put("sessionTxMb", round2(sessionTxBytes / (1024.0 * 1024.0)));
                payload.put("peakRxMbps", round2(peakRxMbps));
                payload.put("peakTxMbps", round2(peakTxMbps));
                payload.put("lastPingMs", lastPingMs);
                payload.put("secondsToNextAutoTest", autoTestMinutes > 0 ? ticksUntilAutoTest : 0);
                tickListener.onLiveTick(payload);
            }
        } catch (Exception ignored) {
        }
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
