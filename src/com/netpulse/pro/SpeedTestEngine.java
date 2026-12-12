package com.netpulse.pro;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class SpeedTestEngine {
    public interface Listener {
        void onProgress(JSONObject payload);
        void onComplete(JSONObject record);
        void onError(String message);
        void onCancelled();
    }

    private static final String[] PING_URLS = new String[]{
        "https://speed.cloudflare.com/__down?bytes=0",
        "https://1.1.1.1/cdn-cgi/trace",
        "https://www.google.com/generate_204"
    };

    private static final String[] DOWNLOAD_URLS = new String[]{
        "https://speed.cloudflare.com/__down?bytes=25000000",
        "https://proof.ovh.net/files/10Mb.dat"
    };

    private static final String UPLOAD_URL = "https://speed.cloudflare.com/__up";

    private final SpeedDbHelper db;
    private final NetworkInspector inspector;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final byte[] uploadPayload;

    public SpeedTestEngine(SpeedDbHelper db, NetworkInspector inspector) {
        this.db = db;
        this.inspector = inspector;
        this.uploadPayload = new byte[16384];
        new Random(42L).nextBytes(this.uploadPayload);
    }

    public boolean isRunning() {
        return running.get();
    }

    public void cancel() {
        cancelled.set(true);
    }

    public boolean start(final String mode, final String triggerType, final Listener listener) {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        cancelled.set(false);

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runSpeedTest(mode, triggerType, listener);
                } catch (Exception e) {
                    if (!cancelled.get() && listener != null) {
                        listener.onError("حدث خطأ أثناء القياس: " + e.getMessage());
                    }
                } finally {
                    running.set(false);
                }
            }
        }, "NetPulse-SpeedTest");
        worker.start();
        return true;
    }

    private void runSpeedTest(String mode, String triggerType, Listener listener) {
        boolean isQuick = "quick".equalsIgnoreCase(mode);
        JSONObject netInfo = inspector.inspect(true);
        if (!netInfo.optBoolean("connected", false)) {
            if (listener != null) {
                listener.onError("لا يوجد اتصال نشط بالشبكة حالياً. تحقق من Wi-Fi أو بيانات الجوال.");
            }
            return;
        }

        emitProgress(listener, "ping", 4, 0, 0, 0, 0, 0, 0, "جاري فحص DNS وزمن الاستجابة...");

        // Phase 1: DNS + Ping + Jitter + Packet Loss
        double dnsMs = 0;
        try {
            long t0 = System.nanoTime();
            InetAddress.getByName("speed.cloudflare.com");
            dnsMs = round1((System.nanoTime() - t0) / 1000000.0);
        } catch (Exception ignored) {
        }

        int probeCount = isQuick ? 5 : 8;
        String activePingUrl = PING_URLS[0];
        // Quick warm-up to pick best responsive endpoint
        boolean warmed = false;
        for (int u = 0; u < PING_URLS.length; u++) {
            if (cancelled.get()) { notifyCancel(listener); return; }
            if (singleHttpPing(PING_URLS[u]) >= 0) {
                activePingUrl = PING_URLS[u];
                warmed = true;
                break;
            }
        }
        if (!warmed) {
            if (listener != null) {
                listener.onError("تعذر الوصول إلى خوادم القياس عبر الإنترنت. تحقق من اتصالك.");
            }
            return;
        }

        List<Double> rtts = new ArrayList<Double>();
        int lost = 0;
        for (int i = 0; i < probeCount; i++) {
            if (cancelled.get()) { notifyCancel(listener); return; }
            double rtt = singleHttpPing(activePingUrl);
            if (rtt >= 0) {
                rtts.add(rtt);
            } else {
                lost++;
            }
            double curPing = average(rtts);
            double curJitter = computeJitter(rtts);
            int pct = 6 + (int) (((i + 1) * 14.0) / probeCount);
            emitProgress(listener, "ping", pct, 0, 0, curPing, curJitter, 0, 0, "قياس البينغ والتذبذب (" + (i + 1) + "/" + probeCount + ")");
            sleepQuiet(70);
        }

        double pingMs = rtts.isEmpty() ? 0 : round1(trimmedAverage(rtts));
        double jitterMs = round1(computeJitter(rtts));
        double packetLoss = round1((lost * 100.0) / probeCount);

        if (cancelled.get()) { notifyCancel(listener); return; }

        // Phase 2: Multi-stream Download Test
        long dlDurationMs = isQuick ? 3600L : 7000L;
        int dlThreads = isQuick ? 3 : 4;
        emitProgress(listener, "download", 22, 0, 0, pingMs, jitterMs, 0, 0, "جاري قياس سرعة التحميل...");

        TransferResult dlRes = measureDownload(dlDurationMs, dlThreads, pingMs, jitterMs, listener);
        if (cancelled.get()) { notifyCancel(listener); return; }

        double downloadMbps = round2(dlRes.steadyMbps);
        double totalBytesUsed = dlRes.totalBytes;

        // Phase 3: Multi-stream Upload Test
        long ulDurationMs = isQuick ? 2800L : 5200L;
        int ulThreads = isQuick ? 2 : 3;
        emitProgress(listener, "upload", 64, downloadMbps, 0, pingMs, jitterMs, bytesToMb(totalBytesUsed), 0, "جاري قياس سرعة الرفع...");

        TransferResult ulRes = measureUpload(ulDurationMs, ulThreads, downloadMbps, pingMs, jitterMs, totalBytesUsed, listener);
        if (cancelled.get()) { notifyCancel(listener); return; }

        double uploadMbps = round2(ulRes.steadyMbps);
        totalBytesUsed += ulRes.totalBytes;
        double dataUsedMb = round2(bytesToMb(totalBytesUsed));

        int qualityScore = computeQualityScore(downloadMbps, uploadMbps, pingMs, jitterMs, packetLoss);

        // Refresh network info once more in case public meta resolved cleanly
        JSONObject finalNet = inspector.inspect(false);
        JSONObject record = new JSONObject();
        try {
            record.put("timestamp", System.currentTimeMillis());
            record.put("testType", triggerType != null && !triggerType.isEmpty() ? triggerType : (isQuick ? "quick" : "full"));
            record.put("downloadMbps", downloadMbps);
            record.put("uploadMbps", uploadMbps);
            record.put("pingMs", pingMs);
            record.put("jitterMs", jitterMs);
            record.put("packetLoss", packetLoss);
            record.put("dnsMs", dnsMs);
            record.put("connType", finalNet.optString("connType", ""));
            record.put("networkName", finalNet.optString("networkName", ""));
            record.put("signalDbm", finalNet.optInt("signalDbm", 0));
            record.put("linkSpeedMbps", finalNet.optInt("linkSpeedMbps", 0));
            record.put("freqMhz", finalNet.optInt("freqMhz", 0));
            record.put("localIp", finalNet.optString("localIp", ""));
            record.put("gatewayIp", finalNet.optString("gatewayIp", ""));
            record.put("dnsServers", finalNet.optString("dnsServers", ""));
            record.put("publicIp", finalNet.optString("publicIp", ""));
            record.put("ispName", finalNet.optString("ispName", ""));
            record.put("serverName", finalNet.optString("serverName", "Cloudflare Edge"));
            record.put("dataUsedMb", dataUsedMb);
            record.put("qualityScore", qualityScore);
            record.put("note", "");

            long rowId = db.insertRecord(record);
            record.put("id", rowId);
            record.put("dlCurve", dlRes.curve);
            record.put("ulCurve", ulRes.curve);
        } catch (Exception ignored) {
        }

        emitProgress(listener, "done", 100, downloadMbps, uploadMbps, pingMs, jitterMs, dataUsedMb, downloadMbps, "اكتمل القياس وحُفظ في السجل المحلي");
        if (listener != null) {
            listener.onComplete(record);
        }
    }

    private TransferResult measureDownload(final long durationMs, int numThreads, double pingMs, double jitterMs, Listener listener) {
        final AtomicLong totalBytes = new AtomicLong(0);
        final AtomicLong steadyBytes = new AtomicLong(0);
        final AtomicBoolean phaseStop = new AtomicBoolean(false);
        final long startNs = System.nanoTime();
        final long warmupMs = Math.min(800L, durationMs / 4L);
        final long warmupEndNs = startNs + warmupMs * 1000000L;

        final CountDownLatch latch = new CountDownLatch(numThreads);
        for (int t = 0; t < numThreads; t++) {
            final int workerIdx = t;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[32768];
                    int urlIdx = 0;
                    try {
                        while (!phaseStop.get() && !cancelled.get()) {
                            HttpURLConnection conn = null;
                            try {
                                String target = DOWNLOAD_URLS[urlIdx % DOWNLOAD_URLS.length] +
                                    (urlIdx == 0 ? "&r=" + System.nanoTime() + "_" + workerIdx : "");
                                conn = (HttpURLConnection) new URL(target).openConnection();
                                conn.setConnectTimeout(4500);
                                conn.setReadTimeout(4500);
                                conn.setUseCaches(false);
                                conn.setRequestProperty("Cache-Control", "no-cache");
                                conn.setRequestProperty("Accept-Encoding", "identity");
                                conn.setRequestProperty("User-Agent", "NetPulsePro/1.0");
                                InputStream is = conn.getInputStream();
                                int n;
                                while (!phaseStop.get() && !cancelled.get() && (n = is.read(buf)) != -1) {
                                    totalBytes.addAndGet(n);
                                    if (System.nanoTime() >= warmupEndNs) {
                                        steadyBytes.addAndGet(n);
                                    }
                                }
                                is.close();
                            } catch (Exception e) {
                                urlIdx++;
                                sleepQuiet(120);
                            } finally {
                                if (conn != null) conn.disconnect();
                            }
                        }
                    } finally {
                        latch.countDown();
                    }
                }
            }, "NetPulse-DL-" + t).start();
        }

        JSONArray curve = new JSONArray();
        long prevBytes = 0;
        long prevTimeNs = startNs;
        double smoothMbps = 0;

        while (!cancelled.get()) {
            sleepQuiet(160);
            long nowNs = System.nanoTime();
            long elapsedMs = (nowNs - startNs) / 1000000L;
            long curBytes = totalBytes.get();
            double dtSec = (nowNs - prevTimeNs) / 1e9;
            if (dtSec > 0.05) {
                double instMbps = ((curBytes - prevBytes) * 8.0) / (dtSec * 1e6);
                smoothMbps = smoothMbps == 0 ? instMbps : (smoothMbps * 0.45 + instMbps * 0.55);
                prevBytes = curBytes;
                prevTimeNs = nowNs;
            }
            try { curve.put(round2(smoothMbps)); } catch (Exception ignored) {}

            double steadySec = Math.max(0.1, (nowNs - warmupEndNs) / 1e9);
            double curSteadyMbps = nowNs > warmupEndNs
                ? (steadyBytes.get() * 8.0) / (steadySec * 1e6)
                : smoothMbps;

            int pct = 22 + (int) Math.min(40.0, (elapsedMs * 40.0) / durationMs);
            emitProgress(
                listener,
                "download",
                pct,
                round2(curSteadyMbps),
                0,
                pingMs,
                jitterMs,
                round2(bytesToMb(curBytes)),
                round2(smoothMbps),
                "جاري قياس سرعة التحميل..."
            );

            if (elapsedMs >= durationMs) {
                break;
            }
        }

        phaseStop.set(true);
        try { latch.await(); } catch (InterruptedException ignored) {}

        long endNs = System.nanoTime();
        double steadySec = (endNs - warmupEndNs) / 1e9;
        double finalMbps;
        if (steadySec > 0.3 && steadyBytes.get() > 0) {
            finalMbps = (steadyBytes.get() * 8.0) / (steadySec * 1e6);
        } else {
            double totalSec = Math.max(0.1, (endNs - startNs) / 1e9);
            finalMbps = (totalBytes.get() * 8.0) / (totalSec * 1e6);
        }
        return new TransferResult(finalMbps, totalBytes.get(), curve);
    }

    private TransferResult measureUpload(
        final long durationMs,
        int numThreads,
        double downloadMbps,
        double pingMs,
        double jitterMs,
        final double priorBytes,
        Listener listener
    ) {
        final AtomicLong totalBytes = new AtomicLong(0);
        final AtomicLong steadyBytes = new AtomicLong(0);
        final AtomicBoolean phaseStop = new AtomicBoolean(false);
        final long startNs = System.nanoTime();
        final long warmupMs = Math.min(700L, durationMs / 4L);
        final long warmupEndNs = startNs + warmupMs * 1000000L;

        // Pick upload request size adaptively so slow links don't stall and fast links saturate
        final int requestSize = downloadMbps > 60 ? (4 * 1024 * 1024) : (downloadMbps > 15 ? (2 * 1024 * 1024) : (512 * 1024));

        final CountDownLatch latch = new CountDownLatch(numThreads);
        for (int t = 0; t < numThreads; t++) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        while (!phaseStop.get() && !cancelled.get()) {
                            HttpURLConnection conn = null;
                            try {
                                conn = (HttpURLConnection) new URL(UPLOAD_URL).openConnection();
                                conn.setRequestMethod("POST");
                                conn.setDoOutput(true);
                                conn.setConnectTimeout(4500);
                                conn.setReadTimeout(4500);
                                conn.setUseCaches(false);
                                conn.setFixedLengthStreamingMode(requestSize);
                                conn.setRequestProperty("Content-Type", "application/octet-stream");
                                conn.setRequestProperty("User-Agent", "NetPulsePro/1.0");

                                OutputStream os = conn.getOutputStream();
                                int sent = 0;
                                while (sent < requestSize && !phaseStop.get() && !cancelled.get()) {
                                    int chunk = Math.min(uploadPayload.length, requestSize - sent);
                                    os.write(uploadPayload, 0, chunk);
                                    sent += chunk;
                                    totalBytes.addAndGet(chunk);
                                    if (System.nanoTime() >= warmupEndNs) {
                                        steadyBytes.addAndGet(chunk);
                                    }
                                }
                                os.flush();
                                os.close();
                                if (!phaseStop.get() && !cancelled.get()) {
                                    try { conn.getResponseCode(); } catch (Exception ignored) {}
                                }
                            } catch (Exception e) {
                                sleepQuiet(180);
                            } finally {
                                if (conn != null) conn.disconnect();
                            }
                        }
                    } finally {
                        latch.countDown();
                    }
                }
            }, "NetPulse-UL-" + t).start();
        }

        JSONArray curve = new JSONArray();
        long prevBytes = 0;
        long prevTimeNs = startNs;
        double smoothMbps = 0;

        while (!cancelled.get()) {
            sleepQuiet(160);
            long nowNs = System.nanoTime();
            long elapsedMs = (nowNs - startNs) / 1000000L;
            long curBytes = totalBytes.get();
            double dtSec = (nowNs - prevTimeNs) / 1e9;
            if (dtSec > 0.05) {
                double instMbps = ((curBytes - prevBytes) * 8.0) / (dtSec * 1e6);
                smoothMbps = smoothMbps == 0 ? instMbps : (smoothMbps * 0.45 + instMbps * 0.55);
                prevBytes = curBytes;
                prevTimeNs = nowNs;
            }
            try { curve.put(round2(smoothMbps)); } catch (Exception ignored) {}

            double steadySec = Math.max(0.1, (nowNs - warmupEndNs) / 1e9);
            double curSteadyMbps = nowNs > warmupEndNs
                ? (steadyBytes.get() * 8.0) / (steadySec * 1e6)
                : smoothMbps;

            int pct = 64 + (int) Math.min(34.0, (elapsedMs * 34.0) / durationMs);
            emitProgress(
                listener,
                "upload",
                pct,
                downloadMbps,
                round2(curSteadyMbps),
                pingMs,
                jitterMs,
                round2(bytesToMb(priorBytes + curBytes)),
                round2(smoothMbps),
                "جاري قياس سرعة الرفع..."
            );

            if (elapsedMs >= durationMs) {
                break;
            }
        }

        phaseStop.set(true);
        try { latch.await(); } catch (InterruptedException ignored) {}

        long endNs = System.nanoTime();
        double steadySec = (endNs - warmupEndNs) / 1e9;
        double finalMbps;
        if (steadySec > 0.3 && steadyBytes.get() > 0) {
            finalMbps = (steadyBytes.get() * 8.0) / (steadySec * 1e6);
        } else {
            double totalSec = Math.max(0.1, (endNs - startNs) / 1e9);
            finalMbps = (totalBytes.get() * 8.0) / (totalSec * 1e6);
        }
        return new TransferResult(finalMbps, totalBytes.get(), curve);
    }

    public double quickLatencyProbe() {
        return singleHttpPing(PING_URLS[0]);
    }

    private double singleHttpPing(String urlStr) {
        HttpURLConnection conn = null;
        try {
            long t0 = System.nanoTime();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("User-Agent", "NetPulsePro/1.0");
            int code = conn.getResponseCode();
            double rtt = (System.nanoTime() - t0) / 1000000.0;
            try {
                InputStream is = conn.getInputStream();
                if (is != null) {
                    byte[] tmp = new byte[512];
                    while (is.read(tmp) != -1) {}
                    is.close();
                }
            } catch (Exception ignored) {}
            if (code >= 200 && code < 400) {
                return rtt;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return -1;
    }

    private int computeQualityScore(double dl, double ul, double ping, double jitter, double loss) {
        // Download: 0..45 pts (logarithmic curve: 5Mbps->18, 25Mbps->30, 100Mbps->42, 200+->45)
        double dlPts = dl <= 0 ? 0 : Math.min(45.0, (Math.log(dl + 1.0) / Math.log(150.0)) * 45.0);
        // Upload: 0..20 pts
        double ulPts = ul <= 0 ? 0 : Math.min(20.0, (Math.log(ul + 1.0) / Math.log(60.0)) * 20.0);
        // Ping: 0..20 pts
        double pingPts;
        if (ping <= 0) pingPts = 0;
        else if (ping <= 20) pingPts = 20;
        else if (ping <= 60) pingPts = 20 - ((ping - 20) * 6.0 / 40.0);
        else if (ping <= 150) pingPts = 14 - ((ping - 60) * 10.0 / 90.0);
        else pingPts = Math.max(0, 4 - ((ping - 150) / 50.0));
        // Jitter: 0..10 pts
        double jitterPts;
        if (jitter <= 5) jitterPts = 10;
        else if (jitter <= 25) jitterPts = 10 - ((jitter - 5) * 6.0 / 20.0);
        else jitterPts = Math.max(0, 4 - ((jitter - 25) / 15.0));
        // Packet loss: 0..5 pts minus extra penalty
        double lossPts = Math.max(-15.0, 5.0 - loss * 2.5);

        int total = (int) Math.round(dlPts + ulPts + pingPts + jitterPts + lossPts);
        return Math.max(0, Math.min(100, total));
    }

    private void emitProgress(
        Listener listener,
        String phase,
        int progress,
        double dlMbps,
        double ulMbps,
        double pingMs,
        double jitterMs,
        double dataUsedMb,
        double liveMbps,
        String statusText
    ) {
        if (listener == null) return;
        try {
            JSONObject p = new JSONObject();
            p.put("phase", phase);
            p.put("progress", progress);
            p.put("downloadMbps", dlMbps);
            p.put("uploadMbps", ulMbps);
            p.put("pingMs", round1(pingMs));
            p.put("jitterMs", round1(jitterMs));
            p.put("dataUsedMb", dataUsedMb);
            p.put("liveMbps", liveMbps);
            p.put("statusText", statusText);
            listener.onProgress(p);
        } catch (Exception ignored) {
        }
    }

    private void notifyCancel(Listener listener) {
        if (listener != null) listener.onCancelled();
    }

    private double average(List<Double> vals) {
        if (vals.isEmpty()) return 0;
        double s = 0;
        for (int i = 0; i < vals.size(); i++) s += vals.get(i);
        return s / vals.size();
    }

    private double trimmedAverage(List<Double> vals) {
        if (vals.size() <= 2) return average(vals);
        double max = -1;
        double sum = 0;
        for (int i = 0; i < vals.size(); i++) {
            double v = vals.get(i);
            sum += v;
            if (v > max) max = v;
        }
        return (sum - max) / (vals.size() - 1);
    }

    private double computeJitter(List<Double> vals) {
        if (vals.size() < 2) return 0;
        double sumDiff = 0;
        for (int i = 1; i < vals.size(); i++) {
            sumDiff += Math.abs(vals.get(i) - vals.get(i - 1));
        }
        return sumDiff / (vals.size() - 1);
    }

    private double bytesToMb(double bytes) {
        return bytes / (1024.0 * 1024.0);
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static class TransferResult {
        final double steadyMbps;
        final long totalBytes;
        final JSONArray curve;

        TransferResult(double steadyMbps, long totalBytes, JSONArray curve) {
            this.steadyMbps = steadyMbps;
            this.totalBytes = totalBytes;
            this.curve = curve;
        }
    }
}
