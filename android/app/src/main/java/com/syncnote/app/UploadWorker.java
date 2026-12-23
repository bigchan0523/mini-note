package com.syncnote.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.ForegroundInfo;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 미니드라이브 보내기를 앱 화면과 상관없이 끝까지 처리한다. (앱을 밀어서 꺼도, 인터넷이 끊겨도, 폰을 껐다 켜도 이어서)
 *
 * 보낼 파일은 앱 전용 폴더 outbox 에 파일로 적어둔다:
 *   {id}.json   보낼 파일 정보(+로그인 정보)      {id}.bin     보낼 파일 복사본
 *   {id}.pos    몇 조각까지 올렸는지               {id}.cancel  취소 표시
 * 다 보내거나 취소하면 모두 지운다. 실행은 안드로이드의 WorkManager 가 맡는다.
 */
public class UploadWorker extends Worker {
    private static final String TAG = "MiniDrive";
    private static final String WORK = "minidrive_upload";
    private static final String CHANNEL = "upload";
    private static final int NOTI_PROGRESS = 1, NOTI_RESULT = 2;
    private static final long GIVE_UP_MS = 24L * 60 * 60 * 1000; // 하루 안에 못 보내면 포기 (web/drive.js 의 정리 기준과 같음)

    /** 화면(DrivePlugin)에 진행 상황을 알리는 통로. 앱 화면이 꺼져 있으면 null */
    interface Screen { void onUpload(JSONObject info); }
    static volatile Screen screen;

    private static volatile boolean running = false;
    private static volatile String currentId = null;
    private static volatile String note = "";
    private static final Object ONE_AT_A_TIME = new Object();

    private long lastNoti = 0;

    public UploadWorker(@NonNull Context context, @NonNull WorkerParameters params) { super(context, params); }

    /* ================= 보낼 목록(outbox) ================= */

    static File outbox(Context c) {
        File d = new File(c.getNoBackupFilesDir(), "outbox");
        d.mkdirs();
        return d;
    }
    private static File f(Context c, String id, String ext) { return new File(outbox(c), id + ext); }

    static void add(Context c, JSONObject job) throws Exception {
        writeText(f(c, job.getString("id"), ".json"), job.toString());
    }
    static void cancel(Context c, String id) throws IOException {
        if (f(c, id, ".json").exists()) writeText(f(c, id, ".cancel"), "1");
    }
    static File binFile(Context c, String id) { return f(c, id, ".bin"); }

    private static List<String> ids(Context c) {
        List<String> out = new ArrayList<>();
        String[] names = outbox(c).list();
        if (names != null) {
            Arrays.sort(names); // id가 만든 시각 순서라 먼저 고른 파일부터
            for (String n : names) if (n.endsWith(".json")) out.add(n.substring(0, n.length() - 5));
        }
        return out;
    }

    /** 화면에 보여줄 현재 상태 */
    static List<JSONObject> list(Context c) {
        List<JSONObject> out = new ArrayList<>();
        for (String id : ids(c)) {
            try { out.add(info(c, id, new JSONObject(readText(f(c, id, ".json"))).getJSONObject("meta"))); }
            catch (Exception e) { Log.w(TAG, "보내기 정보 읽기 실패: " + id, e); }
        }
        return out;
    }
    private static JSONObject info(Context c, String id, JSONObject meta) throws Exception {
        boolean cancelled = f(c, id, ".cancel").exists();
        boolean now = running && id.equals(currentId) && note.isEmpty() && !cancelled;
        return new JSONObject().put("id", id).put("meta", meta).put("running", now)
                .put("done", position(c, id)).put("total", Math.max(0, meta.optInt("chunks")))
                .put("note", cancelled ? "취소하는 중…" : id.equals(currentId) ? note : "");
    }
    private static int position(Context c, String id) {
        try { return Integer.parseInt(readText(f(c, id, ".pos")).trim()); } catch (Exception e) { return 0; }
    }

    static void writeText(File file, String text) throws IOException {
        File tmp = new File(file.getPath() + ".tmp"); // 쓰다가 꺼져도 깨진 파일이 남지 않게
        try (FileOutputStream os = new FileOutputStream(tmp)) { os.write(text.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(file)) throw new IOException("파일을 쓸 수 없어요");
    }
    private static String readText(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            byte[] b = new byte[(int) in.length()];
            in.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    /* ================= 실행 ================= */

    /** 보낼 것이 있으면 작업을 시작한다. 이미 돌고 있으면 끝난 뒤 한 번 더 확인하게 이어 붙인다. */
    static void kick(Context c) {
        if (ids(c).isEmpty()) return;
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(UploadWorker.class)
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(c).enqueueUniqueWork(WORK,
                running ? ExistingWorkPolicy.APPEND_OR_REPLACE : ExistingWorkPolicy.REPLACE, req);
    }

    @NonNull
    @Override
    public Result doWork() {
        synchronized (ONE_AT_A_TIME) {
            running = true;
            try { return sendAll(); }
            finally { running = false; currentId = null; note = ""; tellWaiting(); }
        }
    }

    private Result sendAll() {
        Context c = getApplicationContext();
        int sent = 0, failures = 0;
        List<String> ids;
        while (!(ids = ids(c)).isEmpty()) {
            if (isStopped()) return Result.retry();
            String id = ids.get(0);
            currentId = id;
            int before = position(c, id);
            try {
                if (send(c, id)) sent++;
                note = "";
                failures = 0;
            } catch (DriveUploader.Stopped e) {
                return Result.retry();
            } catch (DriveUploader.TryLater e) {
                Log.w(TAG, "보내기 잠시 멈춤: " + e.getMessage());
                note = e.getMessage();
                tell(c, id);
                if (position(c, id) > before) failures = 0;
                // 몇 번은 바로 다시 해보고, 계속 안 되면 안드로이드에 맡겨 나중에 다시 실행
                if (e.quota || ++failures > 4) return Result.retry();
                for (int i = 0; i < failures * 5 && !isStopped(); i++) {
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { return Result.retry(); }
                }
                note = "";
            }
        }
        if (sent > 0 && screen == null) result(c, "파일 " + sent + "개를 보냈어요", false);
        return Result.success();
    }

    /** 파일 하나 보내기. 보냈으면 true, 취소·실패로 끝났으면 false */
    private boolean send(Context c, String id) throws DriveUploader.TryLater, DriveUploader.Stopped {
        JSONObject meta = null;
        try {
            JSONObject job = new JSONObject(readText(f(c, id, ".json")));
            meta = job.getJSONObject("meta");
            final JSONObject m = meta;
            DriveUploader up = new DriveUploader(job.getJSONObject("auth"), id);
            try {
                if (f(c, id, ".cancel").exists()) throw new DriveUploader.Gone();
                if (System.currentTimeMillis() - meta.getLong("createdAt") > GIVE_UP_MS) throw new Exception("하루 동안 보내지 못해서 취소했어요");
                foreground(c, meta.getString("name"), 0, 0);
                tell(c, id);
                prepare(c, id, job);
                final int total = meta.getInt("chunks");
                up.upload(binFile(c, id), meta, job.getInt("chunkSize"), position(c, id), new DriveUploader.Listener() {
                    public boolean stopped() { return isStopped(); }
                    public boolean cancelled() { return f(c, id, ".cancel").exists(); }
                    public void progress(int uploaded) throws IOException {
                        writeText(f(c, id, ".pos"), String.valueOf(uploaded));
                        tell(c, id);
                        long now = System.currentTimeMillis();
                        if (now - lastNoti > 1000) { lastNoti = now; foreground(c, m.optString("name"), uploaded, total); }
                    }
                });
                finish(c, id, meta, "done", "");
                return true;
            } catch (DriveUploader.TryLater | DriveUploader.Stopped e) {
                throw e;
            } catch (DriveUploader.Gone e) {
                up.remove(Math.max(0, meta.optInt("chunks"))); // 서버에 올라간 조각 정리 (인터넷이 없으면 나중에 다시)
                finish(c, id, meta, "cancelled", "");
                return false;
            } catch (Exception e) {
                Log.e(TAG, "보내기 실패: " + id, e);
                try { up.remove(Math.max(0, meta.optInt("chunks"))); } catch (Exception ignored) {}
                finish(c, id, meta, "failed", String.valueOf(e.getMessage()));
                return false;
            }
        } catch (DriveUploader.TryLater | DriveUploader.Stopped e) {
            throw e;
        } catch (Exception e) {
            Log.e(TAG, "보내기 정보 오류: " + id, e);
            finish(c, id, meta == null ? new JSONObject() : meta, "failed", "보낼 파일 정보를 읽지 못했어요");
            return false;
        }
    }

    /** 고른 파일을 앱 폴더로 복사하고(원본을 지우거나 옮겨도 괜찮게), 실제 크기·썸네일을 채운다. */
    private void prepare(Context c, String id, JSONObject job) throws Exception {
        JSONObject meta = job.getJSONObject("meta");
        if (job.optBoolean("ready")) return;
        File bin = binFile(c, id);
        String uri = job.optString("uri");
        long max = job.getLong("maxSize");
        if (!uri.isEmpty() && !bin.exists()) {
            File tmp = new File(bin.getPath() + ".tmp");
            Uri u = Uri.parse(uri);
            try (InputStream in = c.getContentResolver().openInputStream(u); OutputStream os = new FileOutputStream(tmp)) {
                if (in == null) throw new Exception("파일을 열 수 없어요");
                byte[] buf = new byte[256 * 1024];
                long size = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (isStopped()) throw new DriveUploader.Stopped();
                    if ((size += n) > max) throw new Exception("파일이 너무 커요");
                    os.write(buf, 0, n);
                }
            } catch (SecurityException e) {
                throw new Exception("파일을 읽을 권한이 없어졌어요. 다시 골라 주세요");
            } catch (IOException e) {
                throw new Exception("파일을 읽지 못했어요 (원본이 없거나 저장공간 부족)");
            }
            if (!tmp.renameTo(bin)) throw new Exception("저장공간을 확인하세요");
            release(c, u);
        }
        if (!bin.exists()) throw new Exception("보낼 파일이 없어졌어요");
        int chunk = job.getInt("chunkSize");
        meta.put("size", bin.length()).put("chunks", (int) ((bin.length() + chunk - 1) / chunk));
        if (meta.optString("type").startsWith("image/")) meta.put("thumb", thumb(bin));
        job.put("ready", true);
        add(c, job);
    }
    private static void release(Context c, Uri u) {
        try { c.getContentResolver().releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
    }

    /** 목록에 보일 작은 그림 (96px) */
    private static String thumb(File file) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), o);
            o.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(1, Math.max(o.outWidth, o.outHeight) / 96)));
            o.inJustDecodeBounds = false;
            Bitmap b = BitmapFactory.decodeFile(file.getPath(), o);
            if (b == null) return "";
            float s = Math.min(1f, 96f / Math.max(b.getWidth(), b.getHeight()));
            Matrix m = new Matrix();
            m.postScale(s, s);
            try { // 세로로 찍은 사진이 눕지 않게
                int r = new ExifInterface(file.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
                m.postRotate(r == ExifInterface.ORIENTATION_ROTATE_90 ? 90 : r == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                        : r == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0);
            } catch (Exception ignored) {}
            b = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 60, out);
            return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable e) { // 메모리 부족 포함: 썸네일은 없어도 됨
            return "";
        }
    }

    private void finish(Context c, String id, JSONObject meta, String result, String why) {
        try {
            String uri = new JSONObject(readText(f(c, id, ".json"))).optString("uri");
            if (!uri.isEmpty()) release(c, Uri.parse(uri));
        } catch (Exception ignored) {}
        for (String ext : new String[] { ".json", ".bin", ".bin.tmp", ".pos", ".cancel" }) f(c, id, ext).delete();
        tellResult(id, meta, result, why);
        if (result.equals("failed") && screen == null) result(c, "'" + meta.optString("name") + "' 보내기 실패: " + why, true);
    }

    /* ================= 화면·알림 ================= */

    private void tell(Context c, String id) {
        Screen s = screen;
        if (s == null) return;
        try { s.onUpload(info(c, id, new JSONObject(readText(f(c, id, ".json"))).getJSONObject("meta"))); } catch (Exception ignored) {}
    }
    private void tellResult(String id, JSONObject meta, String result, String why) {
        Screen s = screen;
        if (s == null) return;
        try { s.onUpload(new JSONObject().put("id", id).put("meta", meta).put("result", result).put("note", why)); } catch (Exception ignored) {}
    }
    /** 작업이 멈췄을 때 남은 파일을 '대기 중'으로 표시 */
    private void tellWaiting() {
        Screen s = screen;
        if (s != null) for (JSONObject o : list(getApplicationContext())) s.onUpload(o);
    }

    private static NotificationCompat.Builder builder(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, "파일 보내기", NotificationManager.IMPORTANCE_LOW)); // LOW: 소리·진동 없음
        }
        PendingIntent open = PendingIntent.getActivity(c, 0,
                new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(c, CHANNEL).setContentIntent(open);
    }

    /** 진행 알림을 띄우면서 '포그라운드 작업'으로 등록 → 앱을 꺼도 안드로이드가 죽이지 않음 */
    private void foreground(Context c, String name, int done, int total) {
        if (isStopped()) return; // 멈춘 뒤에 다시 등록하면 진행 알림이 남을 수 있음
        Notification n = builder(c).setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true).setOnlyAlertOnce(true)
                .setContentTitle("파일 보내는 중").setContentText(name).setProgress(total, done, total == 0).build();
        try {
            setForegroundAsync(Build.VERSION.SDK_INT >= 29
                    ? new ForegroundInfo(NOTI_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    : new ForegroundInfo(NOTI_PROGRESS, n)).get();
        } catch (Exception e) {
            // 앱이 꺼진 상태에서 다시 시작된 경우 안드로이드 12+ 가 막을 수 있음 → 일반 백그라운드 작업으로 계속
            Log.w(TAG, "포그라운드 등록 안 됨", e);
        }
    }
    private static void result(Context c, String text, boolean failed) {
        Notification n = builder(c).setAutoCancel(true).setContentTitle("미니드라이브").setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(failed ? android.R.drawable.stat_notify_error : android.R.drawable.stat_sys_upload_done).build();
        try { c.getSystemService(NotificationManager.class).notify(NOTI_RESULT, n); } catch (Exception ignored) {}
    }
}
