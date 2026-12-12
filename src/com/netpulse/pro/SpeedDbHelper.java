package com.netpulse.pro;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class SpeedDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "netpulse_local.db";
    private static final int DB_VERSION = 1;

    public static final String TABLE_RECORDS = "speed_records";
    public static final String TABLE_TIMELINE = "live_timeline";

    private static final int MAX_TIMELINE_ROWS = 12000;

    public SpeedDbHelper(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE " + TABLE_RECORDS + " (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "timestamp INTEGER NOT NULL, " +
            "test_type TEXT NOT NULL, " +
            "download_mbps REAL NOT NULL, " +
            "upload_mbps REAL NOT NULL, " +
            "ping_ms REAL NOT NULL, " +
            "jitter_ms REAL NOT NULL, " +
            "packet_loss REAL NOT NULL, " +
            "dns_ms REAL DEFAULT 0, " +
            "conn_type TEXT DEFAULT '', " +
            "network_name TEXT DEFAULT '', " +
            "signal_dbm INTEGER DEFAULT 0, " +
            "link_speed_mbps INTEGER DEFAULT 0, " +
            "freq_mhz INTEGER DEFAULT 0, " +
            "local_ip TEXT DEFAULT '', " +
            "gateway_ip TEXT DEFAULT '', " +
            "dns_servers TEXT DEFAULT '', " +
            "public_ip TEXT DEFAULT '', " +
            "isp_name TEXT DEFAULT '', " +
            "server_name TEXT DEFAULT '', " +
            "data_used_mb REAL DEFAULT 0, " +
            "quality_score INTEGER DEFAULT 0, " +
            "note TEXT DEFAULT ''" +
            ")"
        );
        db.execSQL("CREATE INDEX idx_records_ts ON " + TABLE_RECORDS + "(timestamp DESC)");

        db.execSQL(
            "CREATE TABLE " + TABLE_TIMELINE + " (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "timestamp INTEGER NOT NULL, " +
            "rx_mbps REAL NOT NULL, " +
            "tx_mbps REAL NOT NULL, " +
            "ping_ms REAL DEFAULT -1, " +
            "conn_type TEXT DEFAULT '', " +
            "signal_dbm INTEGER DEFAULT 0" +
            ")"
        );
        db.execSQL("CREATE INDEX idx_timeline_ts ON " + TABLE_TIMELINE + "(timestamp DESC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Reserved for future schema migrations
    }

    public synchronized long insertRecord(JSONObject rec) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("timestamp", rec.optLong("timestamp", System.currentTimeMillis()));
        cv.put("test_type", rec.optString("testType", "full"));
        cv.put("download_mbps", rec.optDouble("downloadMbps", 0.0));
        cv.put("upload_mbps", rec.optDouble("uploadMbps", 0.0));
        cv.put("ping_ms", rec.optDouble("pingMs", 0.0));
        cv.put("jitter_ms", rec.optDouble("jitterMs", 0.0));
        cv.put("packet_loss", rec.optDouble("packetLoss", 0.0));
        cv.put("dns_ms", rec.optDouble("dnsMs", 0.0));
        cv.put("conn_type", rec.optString("connType", ""));
        cv.put("network_name", rec.optString("networkName", ""));
        cv.put("signal_dbm", rec.optInt("signalDbm", 0));
        cv.put("link_speed_mbps", rec.optInt("linkSpeedMbps", 0));
        cv.put("freq_mhz", rec.optInt("freqMhz", 0));
        cv.put("local_ip", rec.optString("localIp", ""));
        cv.put("gateway_ip", rec.optString("gatewayIp", ""));
        cv.put("dns_servers", rec.optString("dnsServers", ""));
        cv.put("public_ip", rec.optString("publicIp", ""));
        cv.put("isp_name", rec.optString("ispName", ""));
        cv.put("server_name", rec.optString("serverName", ""));
        cv.put("data_used_mb", rec.optDouble("dataUsedMb", 0.0));
        cv.put("quality_score", rec.optInt("qualityScore", 0));
        cv.put("note", rec.optString("note", ""));
        return db.insert(TABLE_RECORDS, null, cv);
    }

    public synchronized void insertLiveSample(long timestamp, double rxMbps, double txMbps, double pingMs, String connType, int signalDbm) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("timestamp", timestamp);
        cv.put("rx_mbps", rxMbps);
        cv.put("tx_mbps", txMbps);
        cv.put("ping_ms", pingMs);
        cv.put("conn_type", connType == null ? "" : connType);
        cv.put("signal_dbm", signalDbm);
        db.insert(TABLE_TIMELINE, null, cv);

        // Periodically prune old live samples to keep DB lightweight
        if ((timestamp / 1000L) % 60L == 0L) {
            db.execSQL(
                "DELETE FROM " + TABLE_TIMELINE +
                " WHERE id NOT IN (SELECT id FROM " + TABLE_TIMELINE + " ORDER BY timestamp DESC LIMIT " + MAX_TIMELINE_ROWS + ")"
            );
        }
    }

    public synchronized String getLiveTimelineJson(int rangeMinutes) {
        SQLiteDatabase db = getReadableDatabase();
        JSONArray arr = new JSONArray();
        long cutoff = rangeMinutes > 0 ? (System.currentTimeMillis() - (long) rangeMinutes * 60L * 1000L) : 0L;
        Cursor c = null;
        try {
            String sql = cutoff > 0
                ? "SELECT timestamp, rx_mbps, tx_mbps, ping_ms, conn_type, signal_dbm FROM " + TABLE_TIMELINE + " WHERE timestamp >= ? ORDER BY timestamp ASC LIMIT 1200"
                : "SELECT timestamp, rx_mbps, tx_mbps, ping_ms, conn_type, signal_dbm FROM " + TABLE_TIMELINE + " ORDER BY timestamp DESC LIMIT 500";
            String[] args = cutoff > 0 ? new String[]{String.valueOf(cutoff)} : null;
            c = db.rawQuery(sql, args);
            List<JSONObject> rows = new ArrayList<JSONObject>();
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("timestamp", c.getLong(0));
                o.put("rxMbps", round2(c.getDouble(1)));
                o.put("txMbps", round2(c.getDouble(2)));
                o.put("pingMs", round1(c.getDouble(3)));
                o.put("connType", c.getString(4));
                o.put("signalDbm", c.getInt(5));
                rows.add(o);
            }
            if (cutoff == 0) {
                for (int i = rows.size() - 1; i >= 0; i--) {
                    arr.put(rows.get(i));
                }
            } else {
                for (int i = 0; i < rows.size(); i++) {
                    arr.put(rows.get(i));
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return arr.toString();
    }

    public synchronized String getRecordsJson(int rangeHours, String connFilter, String typeFilter, int limit) {
        SQLiteDatabase db = getReadableDatabase();
        JSONArray arr = new JSONArray();
        List<String> where = new ArrayList<String>();
        List<String> args = new ArrayList<String>();

        if (rangeHours > 0) {
            long cutoff = System.currentTimeMillis() - (long) rangeHours * 3600L * 1000L;
            where.add("timestamp >= ?");
            args.add(String.valueOf(cutoff));
        }
        if (connFilter != null && !connFilter.isEmpty() && !"all".equalsIgnoreCase(connFilter)) {
            if ("wifi".equalsIgnoreCase(connFilter)) {
                where.add("conn_type LIKE ?");
                args.add("%Wi-Fi%");
            } else if ("mobile".equalsIgnoreCase(connFilter)) {
                where.add("(conn_type LIKE ? OR conn_type LIKE ? OR conn_type LIKE ? OR conn_type LIKE ?)");
                args.add("%5G%");
                args.add("%4G%");
                args.add("%3G%");
                args.add("%Mobile%");
            }
        }
        if (typeFilter != null && !typeFilter.isEmpty() && !"all".equalsIgnoreCase(typeFilter)) {
            where.add("test_type = ?");
            args.add(typeFilter);
        }

        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(TABLE_RECORDS);
        if (!where.isEmpty()) {
            sql.append(" WHERE ");
            for (int i = 0; i < where.size(); i++) {
                if (i > 0) sql.append(" AND ");
                sql.append(where.get(i));
            }
        }
        sql.append(" ORDER BY timestamp DESC");
        if (limit > 0) {
            sql.append(" LIMIT ").append(limit);
        }

        Cursor c = null;
        try {
            c = db.rawQuery(sql.toString(), args.toArray(new String[args.size()]));
            while (c.moveToNext()) {
                arr.put(cursorToJson(c));
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return arr.toString();
    }

    public synchronized String getStatsJson(int rangeHours, String connFilter) {
        SQLiteDatabase db = getReadableDatabase();
        JSONObject out = new JSONObject();
        List<String> where = new ArrayList<String>();
        List<String> args = new ArrayList<String>();

        if (rangeHours > 0) {
            long cutoff = System.currentTimeMillis() - (long) rangeHours * 3600L * 1000L;
            where.add("timestamp >= ?");
            args.add(String.valueOf(cutoff));
        }
        if (connFilter != null && !connFilter.isEmpty() && !"all".equalsIgnoreCase(connFilter)) {
            if ("wifi".equalsIgnoreCase(connFilter)) {
                where.add("conn_type LIKE ?");
                args.add("%Wi-Fi%");
            } else if ("mobile".equalsIgnoreCase(connFilter)) {
                where.add("(conn_type LIKE ? OR conn_type LIKE ? OR conn_type LIKE ? OR conn_type LIKE ?)");
                args.add("%5G%");
                args.add("%4G%");
                args.add("%3G%");
                args.add("%Mobile%");
            }
        }

        StringBuilder sql = new StringBuilder(
            "SELECT timestamp, download_mbps, upload_mbps, ping_ms, jitter_ms, packet_loss, data_used_mb, quality_score FROM "
        ).append(TABLE_RECORDS);
        if (!where.isEmpty()) {
            sql.append(" WHERE ");
            for (int i = 0; i < where.size(); i++) {
                if (i > 0) sql.append(" AND ");
                sql.append(where.get(i));
            }
        }
        sql.append(" ORDER BY timestamp ASC");

        int count = 0;
        double sumDown = 0, maxDown = 0, minDown = Double.MAX_VALUE;
        double sumUp = 0, maxUp = 0, minUp = Double.MAX_VALUE;
        double sumPing = 0, minPing = Double.MAX_VALUE, maxPing = 0;
        double sumJitter = 0;
        double totalData = 0;
        int sumQuality = 0;
        int excellent = 0, good = 0, fair = 0, poor = 0;
        int stableCount = 0;

        double[] hourDownSum = new double[24];
        double[] hourUpSum = new double[24];
        double[] hourPingSum = new double[24];
        int[] hourCounts = new int[24];

        Calendar cal = Calendar.getInstance();
        Cursor c = null;
        try {
            c = db.rawQuery(sql.toString(), args.toArray(new String[args.size()]));
            while (c.moveToNext()) {
                long ts = c.getLong(0);
                double down = c.getDouble(1);
                double up = c.getDouble(2);
                double ping = c.getDouble(3);
                double jitter = c.getDouble(4);
                double loss = c.getDouble(5);
                double dataMb = c.getDouble(6);
                int q = c.getInt(7);

                count++;
                sumDown += down;
                if (down > maxDown) maxDown = down;
                if (down < minDown) minDown = down;

                sumUp += up;
                if (up > maxUp) maxUp = up;
                if (up < minUp) minUp = up;

                sumPing += ping;
                if (ping > 0 && ping < minPing) minPing = ping;
                if (ping > maxPing) maxPing = ping;

                sumJitter += jitter;
                totalData += dataMb;
                sumQuality += q;

                if (q >= 80) excellent++;
                else if (q >= 60) good++;
                else if (q >= 40) fair++;
                else poor++;

                if (loss < 2.0 && jitter < 25.0 && down > 1.0) {
                    stableCount++;
                }

                cal.setTimeInMillis(ts);
                int h = cal.get(Calendar.HOUR_OF_DAY);
                hourDownSum[h] += down;
                hourUpSum[h] += up;
                hourPingSum[h] += ping;
                hourCounts[h]++;
            }

            out.put("count", count);
            out.put("avgDown", count > 0 ? round2(sumDown / count) : 0);
            out.put("maxDown", count > 0 ? round2(maxDown) : 0);
            out.put("minDown", count > 0 && minDown < Double.MAX_VALUE ? round2(minDown) : 0);
            out.put("avgUp", count > 0 ? round2(sumUp / count) : 0);
            out.put("maxUp", count > 0 ? round2(maxUp) : 0);
            out.put("minUp", count > 0 && minUp < Double.MAX_VALUE ? round2(minUp) : 0);
            out.put("avgPing", count > 0 ? round1(sumPing / count) : 0);
            out.put("minPing", count > 0 && minPing < Double.MAX_VALUE ? round1(minPing) : 0);
            out.put("maxPing", count > 0 ? round1(maxPing) : 0);
            out.put("avgJitter", count > 0 ? round1(sumJitter / count) : 0);
            out.put("totalDataMb", round1(totalData));
            out.put("avgQuality", count > 0 ? Math.round((float) sumQuality / count) : 0);
            out.put("stabilityPct", count > 0 ? Math.round((stableCount * 100.0f) / count) : 0);

            JSONObject dist = new JSONObject();
            dist.put("excellent", excellent);
            dist.put("good", good);
            dist.put("fair", fair);
            dist.put("poor", poor);
            out.put("distribution", dist);

            JSONArray hourly = new JSONArray();
            for (int h = 0; h < 24; h++) {
                JSONObject ho = new JSONObject();
                ho.put("hour", h);
                ho.put("count", hourCounts[h]);
                ho.put("avgDown", hourCounts[h] > 0 ? round2(hourDownSum[h] / hourCounts[h]) : 0);
                ho.put("avgUp", hourCounts[h] > 0 ? round2(hourUpSum[h] / hourCounts[h]) : 0);
                ho.put("avgPing", hourCounts[h] > 0 ? round1(hourPingSum[h] / hourCounts[h]) : 0);
                hourly.put(ho);
            }
            out.put("hourly", hourly);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out.toString();
    }

    public synchronized boolean deleteRecord(long id) {
        SQLiteDatabase db = getWritableDatabase();
        return db.delete(TABLE_RECORDS, "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    public synchronized boolean updateNote(long id, String note) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("note", note == null ? "" : note);
        return db.update(TABLE_RECORDS, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    public synchronized void clearAllRecords() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE_RECORDS, null, null);
    }

    public synchronized void clearTimeline() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE_TIMELINE, null, null);
    }

    public synchronized String exportAllJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("app", "NetPulse Pro");
            root.put("version", "1.0.0");
            root.put("exportedAt", System.currentTimeMillis());
            root.put("records", new JSONArray(getRecordsJson(0, "all", "all", 0)));
            root.put("timeline", new JSONArray(getLiveTimelineJson(0)));
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    public synchronized int importJson(String jsonStr) {
        int imported = 0;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            JSONObject root = new JSONObject(jsonStr);
            JSONArray records = root.optJSONArray("records");
            if (records != null) {
                for (int i = 0; i < records.length(); i++) {
                    JSONObject rec = records.optJSONObject(i);
                    if (rec == null) continue;
                    long ts = rec.optLong("timestamp", 0);
                    if (ts <= 0) continue;
                    // Avoid duplicate timestamp import
                    Cursor c = db.rawQuery("SELECT id FROM " + TABLE_RECORDS + " WHERE timestamp = ? LIMIT 1", new String[]{String.valueOf(ts)});
                    boolean exists = c.moveToFirst();
                    c.close();
                    if (!exists) {
                        insertRecord(rec);
                        imported++;
                    }
                }
            }
            db.setTransactionSuccessful();
        } catch (Exception ignored) {
        } finally {
            db.endTransaction();
        }
        return imported;
    }

    public synchronized String exportCsv() {
        StringBuilder sb = new StringBuilder();
        // UTF-8 BOM for Arabic Excel compatibility
        sb.append('\uFEFF');
        sb.append("ID,DateTime,TestType,Download_Mbps,Upload_Mbps,Ping_ms,Jitter_ms,PacketLoss_Pct,DNS_ms,ConnectionType,NetworkName,Signal_dBm,LinkSpeed_Mbps,Frequency_MHz,LocalIP,GatewayIP,DNS,PublicIP,ISP,Server,DataUsed_MB,QualityScore,Note\n");

        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM " + TABLE_RECORDS + " ORDER BY timestamp DESC", null);
            while (c.moveToNext()) {
                sb.append(c.getLong(c.getColumnIndexOrThrow("id"))).append(',');
                sb.append(csvEsc(sdf.format(new Date(c.getLong(c.getColumnIndexOrThrow("timestamp")))))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("test_type")))).append(',');
                sb.append(round2(c.getDouble(c.getColumnIndexOrThrow("download_mbps")))).append(',');
                sb.append(round2(c.getDouble(c.getColumnIndexOrThrow("upload_mbps")))).append(',');
                sb.append(round1(c.getDouble(c.getColumnIndexOrThrow("ping_ms")))).append(',');
                sb.append(round1(c.getDouble(c.getColumnIndexOrThrow("jitter_ms")))).append(',');
                sb.append(round1(c.getDouble(c.getColumnIndexOrThrow("packet_loss")))).append(',');
                sb.append(round1(c.getDouble(c.getColumnIndexOrThrow("dns_ms")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("conn_type")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("network_name")))).append(',');
                sb.append(c.getInt(c.getColumnIndexOrThrow("signal_dbm"))).append(',');
                sb.append(c.getInt(c.getColumnIndexOrThrow("link_speed_mbps"))).append(',');
                sb.append(c.getInt(c.getColumnIndexOrThrow("freq_mhz"))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("local_ip")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("gateway_ip")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("dns_servers")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("public_ip")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("isp_name")))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("server_name")))).append(',');
                sb.append(round2(c.getDouble(c.getColumnIndexOrThrow("data_used_mb")))).append(',');
                sb.append(c.getInt(c.getColumnIndexOrThrow("quality_score"))).append(',');
                sb.append(csvEsc(c.getString(c.getColumnIndexOrThrow("note")))).append('\n');
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return sb.toString();
    }

    private JSONObject cursorToJson(Cursor c) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", c.getLong(c.getColumnIndexOrThrow("id")));
            o.put("timestamp", c.getLong(c.getColumnIndexOrThrow("timestamp")));
            o.put("testType", c.getString(c.getColumnIndexOrThrow("test_type")));
            o.put("downloadMbps", round2(c.getDouble(c.getColumnIndexOrThrow("download_mbps"))));
            o.put("uploadMbps", round2(c.getDouble(c.getColumnIndexOrThrow("upload_mbps"))));
            o.put("pingMs", round1(c.getDouble(c.getColumnIndexOrThrow("ping_ms"))));
            o.put("jitterMs", round1(c.getDouble(c.getColumnIndexOrThrow("jitter_ms"))));
            o.put("packetLoss", round1(c.getDouble(c.getColumnIndexOrThrow("packet_loss"))));
            o.put("dnsMs", round1(c.getDouble(c.getColumnIndexOrThrow("dns_ms"))));
            o.put("connType", c.getString(c.getColumnIndexOrThrow("conn_type")));
            o.put("networkName", c.getString(c.getColumnIndexOrThrow("network_name")));
            o.put("signalDbm", c.getInt(c.getColumnIndexOrThrow("signal_dbm")));
            o.put("linkSpeedMbps", c.getInt(c.getColumnIndexOrThrow("link_speed_mbps")));
            o.put("freqMhz", c.getInt(c.getColumnIndexOrThrow("freq_mhz")));
            o.put("localIp", c.getString(c.getColumnIndexOrThrow("local_ip")));
            o.put("gatewayIp", c.getString(c.getColumnIndexOrThrow("gateway_ip")));
            o.put("dnsServers", c.getString(c.getColumnIndexOrThrow("dns_servers")));
            o.put("publicIp", c.getString(c.getColumnIndexOrThrow("public_ip")));
            o.put("ispName", c.getString(c.getColumnIndexOrThrow("isp_name")));
            o.put("serverName", c.getString(c.getColumnIndexOrThrow("server_name")));
            o.put("dataUsedMb", round2(c.getDouble(c.getColumnIndexOrThrow("data_used_mb"))));
            o.put("qualityScore", c.getInt(c.getColumnIndexOrThrow("quality_score")));
            o.put("note", c.getString(c.getColumnIndexOrThrow("note")));
        } catch (Exception ignored) {
        }
        return o;
    }

    private String csvEsc(String s) {
        if (s == null) return "";
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
