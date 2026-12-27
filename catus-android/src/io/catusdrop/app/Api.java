package io.catusdrop.app;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.function.IntConsumer;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

final class Api {
    private static final int BUFFER_SIZE = 16 * 1024;
    private static final int MAX_JSON_BYTES = 64 * 1024;
    private static final long CHECK_DELAY_MS = 12_000;

    private Api() {}

    static boolean paired(Context c) {
        return readConfig(c) != null;
    }

    static void execute(Context c, Store.Row r, IntConsumer progress) throws IOException {
        Config config = readConfig(c);
        if (config == null) {
            r.pause("请先配对服务器");
            return;
        }

        File audio = null;
        String path = "/jobs";
        String method = "POST";
        switch (r.state) {
            case Store.UPLOAD:
                audio = r.file(c);
                if (!audio.isFile() || audio.length() == 0) {
                    r.pause("找不到可上传的音频");
                    return;
                }
                try {
                    OffsetDateTime.parse(r.captured);
                } catch (DateTimeParseException e) {
                    r.pause("拍摄时间格式错误");
                    return;
                }
                break;
            case Store.CHECK:
            case Store.RETRY:
                if (!validJobId(r.remote)) {
                    r.pause("缺少有效的服务器任务编号");
                    return;
                }
                path += "/" + encode(r.remote);
                if (Store.CHECK.equals(r.state)) {
                    method = "GET";
                } else {
                    path += "/retry";
                }
                break;
            default:
                throw new IllegalArgumentException("任务状态不支持服务器请求");
        }

        URL url = new URL(config.base + path);
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(30_000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + config.token);
            if (audio != null) {
                connection.setRequestProperty("Content-Type", "audio/mp4");
                connection.setRequestProperty("X-Captured-At", r.captured);
                connection.setRequestProperty("X-Filename", encode(r.name));
                connection.setRequestProperty("X-Source-Type", r.sourceType);
                connection.setRequestProperty("X-Request-Id", r.id);
                upload(connection, audio, progress);
            }

            int code = connection.getResponseCode();
            if (code == 200 || code == 201 || code == 202) {
                JSONObject response;
                try (InputStream input = connection.getInputStream()) {
                    response = readJson(input);
                } catch (JSONException e) {
                    throw new IOException("服务器返回的任务信息无法读取");
                }
                applyResponse(r, response, config.token);
            } else if (code < 0 || code == 408 || code == 425 || code == 429 || code >= 500) {
                throw new IOException("服务器暂时无法处理任务");
            } else if (code == 401 || code == 403) {
                r.pause("服务器配对已失效，请重新配对");
            } else if (code == 404 && audio == null) {
                r.pause("服务器找不到该任务");
            } else if (code == 413) {
                r.pause("音频超过服务器允许的大小");
            } else {
                r.pause("服务器拒绝了该请求");
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void upload(HttpsURLConnection connection, File audio, IntConsumer progress)
            throws IOException {
        long size = audio.length();
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(size);
        long written = 0;
        int lastPercent = 0;
        progress.accept(lastPercent);
        try (InputStream input = new FileInputStream(audio);
             OutputStream output = connection.getOutputStream()) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                written += count;
                int percent = (int) Math.min(99, written * 100.0 / size);
                if (percent > lastPercent) {
                    progress.accept(percent);
                    lastPercent = percent;
                }
            }
        }
        progress.accept(100);
    }

    private static void applyResponse(Store.Row r, JSONObject json, String token) throws IOException {
        String id = string(json, "id");
        String status = string(json, "status");
        if (!validJobId(id) || (!Store.UPLOAD.equals(r.state) && !r.remote.equals(id))) {
            throw new IOException("服务器返回的任务编号无效");
        }

        String state;
        switch (status) {
            case "queued":
            case "transcribing":
            case "polishing":
            case "saving":
                state = Store.CHECK;
                break;
            case "done":
                state = Store.DONE;
                break;
            case "failed":
                state = Store.RETRY;
                break;
            default:
                throw new IOException("服务器返回了未知的任务状态");
        }

        r.ready();
        r.remote = id;
        r.status = status;
        r.title = withoutToken(string(json, "title"), token);
        r.state = state;
        if (Store.CHECK.equals(state)) {
            r.due = System.currentTimeMillis() + CHECK_DELAY_MS;
        } else if (Store.DONE.equals(state)) {
            r.due = Store.PAUSED;
        } else {
            String error = withoutToken(string(json, "error"), token).trim();
            r.pause(error.isEmpty() ? "服务器处理失败，可以重试" : error);
        }
    }

    private static Config readConfig(Context c) {
        try (InputStream input = new FileInputStream(new File(c.getFilesDir(), "config.json"))) {
            JSONObject json = readJson(input);
            String base = string(json, "base_url").trim();
            String token = string(json, "token").trim();
            URL url = new URL(base);
            if (!"https".equals(url.getProtocol()) || url.getHost().isEmpty() || url.getUserInfo() != null
                    || url.getQuery() != null || url.getRef() != null || !validToken(token)) {
                return null;
            }
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            return new Config(base, token);
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private static JSONObject readJson(InputStream input) throws IOException, JSONException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[BUFFER_SIZE];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (count > MAX_JSON_BYTES - output.size()) {
                throw new IOException("服务器返回的任务信息过大");
            }
            output.write(buffer, 0, count);
        }
        return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
    }

    private static String string(JSONObject json, String key) {
        Object value = json.opt(key);
        return value instanceof String ? (String) value : "";
    }

    private static boolean validToken(String token) {
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (ch <= ' ' || ch > '~') {
                return false;
            }
        }
        return !token.isEmpty();
    }

    private static boolean validJobId(String id) {
        return !id.isEmpty() && !".".equals(id) && !"..".equals(id);
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20");
    }

    private static String withoutToken(String value, String token) {
        return value.replace(token, "••••");
    }

    private static final class Config {
        final String base;
        final String token;

        Config(String base, String token) {
            this.base = base;
            this.token = token;
        }
    }
}
