package com.syncnote.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 파일 하나를 768KB 조각으로 나눠 Firestore에 올린다. (서버에 저장하는 모양은 web/drive.js 와 같음)
 * 안드로이드 기능은 쓰지 않고 통신만 한다. 언제 실행할지·알림·재시도는 UploadWorker.java 담당.
 */
class DriveUploader {
    private static final int PARALLEL = 4;            // 동시에 올리는 조각 수
    static String FIRESTORE = "https://firestore.googleapis.com/v1/";
    static String TOKEN_URL = "https://securetoken.googleapis.com/v1/token";

    /** 잠깐 안 되는 것 (인터넷 끊김, 서버 과부하, 하루 사용량 초과) → 나중에 이어서 */
    static class TryLater extends Exception {
        final boolean quota;
        TryLater(String msg, boolean quota) { super(msg); this.quota = quota; }
    }
    /** 올리는 사이에 사용자가 취소했거나 다른 기기에서 지움 */
    static class Gone extends Exception {}
    /** 안드로이드가 작업을 멈추라고 함 */
    static class Stopped extends Exception {}

    interface Listener {
        boolean stopped();
        boolean cancelled();
        /** 앞에서부터 빠짐없이 올라간 조각 수. 다음에 여기부터 이어서 올린다. */
        void progress(int uploaded) throws IOException;
    }

    private final JSONObject auth;    // uid, projectId, apiKey, refreshToken
    private final String root;        // projects/…/documents
    private final String filePath;    // …/users/{uid}/drive/{파일id}
    private String idToken;

    DriveUploader(JSONObject auth, String fileId) throws JSONException {
        this.auth = auth;
        root = "projects/" + auth.getString("projectId") + "/databases/(default)/documents";
        filePath = root + "/users/" + auth.getString("uid") + "/drive/" + fileId;
    }

    /** meta: 파일 목록에 보일 정보. from: 지난번에 어디까지 올렸는지 */
    void upload(File file, JSONObject meta, int chunkSize, int from, Listener on) throws Exception {
        final int chunks = meta.getInt("chunks");
        if (from == 0) commit(new JSONObject().put("update", new JSONObject().put("name", filePath).put("fields", fields(meta))));

        final AtomicInteger next = new AtomicInteger(from);
        final TreeSet<Integer> finished = new TreeSet<>();
        final int[] uploaded = { from };
        final Exception[] error = { null };
        Thread[] threads = new Thread[PARALLEL];
        for (int t = 0; t < PARALLEL; t++) {
            threads[t] = new Thread(() -> {
                try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
                    int i;
                    while ((i = next.getAndIncrement()) < chunks) {
                        synchronized (error) { if (error[0] != null) return; }
                        if (on.cancelled()) throw new Gone();
                        if (on.stopped()) throw new Stopped();
                        long offset = (long) i * chunkSize;
                        byte[] buf = new byte[(int) Math.min(chunkSize, in.length() - offset)];
                        in.seek(offset);
                        in.readFully(buf);
                        JSONObject bytes = new JSONObject().put("bytesValue", android.util.Base64.encodeToString(buf, android.util.Base64.NO_WRAP));
                        commit(new JSONObject().put("update", new JSONObject()
                                .put("name", filePath + "/chunks/" + i).put("fields", new JSONObject().put("d", bytes))));
                        synchronized (finished) {
                            finished.add(i);
                            while (finished.remove(uploaded[0])) uploaded[0]++;
                            on.progress(uploaded[0]);
                        }
                    }
                } catch (Exception e) {
                    synchronized (error) { if (error[0] == null) error[0] = e; }
                }
            });
            threads[t].start();
        }
        for (Thread t : threads) t.join();
        if (error[0] != null) throw error[0];
        if (on.cancelled()) throw new Gone();

        // 다 올렸으니 다른 기기가 받을 수 있게 표시. 그 사이 목록에서 지워졌으면 되살리지 않는다(exists 조건).
        commit(new JSONObject()
                .put("update", new JSONObject().put("name", filePath)
                        .put("fields", new JSONObject().put("state", new JSONObject().put("stringValue", "ready"))))
                .put("updateMask", new JSONObject().put("fieldPaths", new JSONArray().put("state")))
                .put("currentDocument", new JSONObject().put("exists", true)));
    }

    /** 올리다 만 조각과 목록을 서버에서 지운다. */
    void remove(int chunks) throws Exception {
        for (int i = 0; i < chunks; i += 200) {
            JSONObject[] writes = new JSONObject[Math.min(200, chunks - i)];
            for (int j = 0; j < writes.length; j++) writes[j] = new JSONObject().put("delete", filePath + "/chunks/" + (i + j));
            commit(writes);
        }
        commit(new JSONObject().put("delete", filePath));
    }

    /* ---------- 통신 ---------- */

    private void commit(JSONObject... writes) throws Exception {
        JSONArray list = new JSONArray();
        for (JSONObject w : writes) list.put(w);
        byte[] body = new JSONObject().put("writes", list).toString().getBytes(StandardCharsets.UTF_8);
        String url = FIRESTORE + root + ":commit";
        String used = token(null);
        Reply r = post(url, "application/json", body, used);
        if (r.code == 401) r = post(url, "application/json", body, token(used)); // 로그인 토큰(1시간짜리) 만료 → 새로 받기
        if (r.code == 200) return;
        if (r.code == 404) throw new Gone();
        if (r.code == 429 || r.text.contains("RESOURCE_EXHAUSTED")) {
            throw new TryLater("오늘 무료 사용량을 다 썼어요. 나중에 자동으로 다시 보내요", true);
        }
        if (r.code >= 500 || r.code == 408 || r.code == 409) throw new TryLater("서버가 잠깐 응답하지 않아요. 자동으로 다시 보내요", false);
        throw new Exception("서버 오류 " + r.code);
    }

    /** expired 와 같은 토큰이면 새로 받는다. 여러 스레드가 동시에 불러도 한 번만 받음. */
    private synchronized String token(String expired) throws Exception {
        if (idToken != null && !idToken.equals(expired)) return idToken;
        String form = "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(auth.getString("refreshToken"), "UTF-8");
        Reply r = post(TOKEN_URL + "?key=" + auth.getString("apiKey"), "application/x-www-form-urlencoded",
                form.getBytes(StandardCharsets.UTF_8), null);
        if (r.code == 429 || r.code >= 500) throw new TryLater("서버가 잠깐 응답하지 않아요. 자동으로 다시 보내요", false);
        if (r.code != 200) throw new Exception("로그인이 풀렸어요. 다시 로그인한 뒤 보내세요");
        idToken = new JSONObject(r.text).getString("id_token");
        return idToken;
    }

    private static class Reply { int code; String text; }

    private static Reply post(String url, String type, byte[] body, String token) throws TryLater {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Content-Type", type);
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            try (OutputStream os = c.getOutputStream()) { os.write(body); }
            Reply r = new Reply();
            r.code = c.getResponseCode();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = r.code < 400 ? c.getInputStream() : c.getErrorStream()) {
                byte[] buf = new byte[8192];
                int n;
                while (in != null && (n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            r.text = out.toString("UTF-8");
            return r;
        } catch (IOException e) {
            throw new TryLater("인터넷 연결을 기다리는 중", false);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 일반 JSON → Firestore 형식 (글자, 정수, 묶음만 사용) */
    private static JSONObject fields(JSONObject o) throws JSONException {
        JSONObject out = new JSONObject();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = o.get(k);
            JSONObject f = new JSONObject();
            if (v instanceof JSONObject) f.put("mapValue", new JSONObject().put("fields", fields((JSONObject) v)));
            else if (v instanceof Number) f.put("integerValue", String.valueOf(((Number) v).longValue()));
            else f.put("stringValue", String.valueOf(v));
            out.put(k, f);
        }
        return out;
    }
}
