package io.catusdrop.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.net.*;
import android.provider.OpenableColumns;
import android.util.Base64;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.util.*;
import java.util.function.IntConsumer;
import javax.net.ssl.*;

final class MacUpload {
    private static final int BLOCK = 256 * 1024;

    static void send(Context context, Store db, Store.Row row, IntConsumer progress) {
        send(context,db,row,progress,null);
    }

    static void send(Context context, Store db, Store.Row row, IntConsumer progress, Direct direct) {
        ContentResolver resolver = context.getContentResolver();
        Uri uri = Uri.parse(row.uri);
        try {
            File config = new File(context.getFilesDir(), "mac.json");
            if (!config.isFile()) {
                row.pause("请先配对 Mac");
                return;
            }
            JSONObject settings = new JSONObject(new String(Files.readAllBytes(config.toPath()), StandardCharsets.UTF_8));
            String display = Audio.queryText(resolver, uri, OpenableColumns.DISPLAY_NAME);
            String mime = resolver.getType(uri);
            if (mime != null && !mime.startsWith("image/") && !mime.startsWith("video/")
                    && !mime.equals("application/octet-stream")) {
                row.state = Store.SOURCE;
                row.pause("仅支持图片和视频");
                return;
            }
            String name = display == null ? "" : display.trim();
            if (name.isEmpty() || name.lastIndexOf('.') <= 0) {
                String ext = mime == null ? null : android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                if (ext == null || mime.equals("application/octet-stream")) {
                    row.state = Store.SOURCE;
                    row.pause("无法确定文件格式，请从相册重新分享");
                    return;
                }
                if (name.isEmpty()) name = (mime.startsWith("image/") ? "图片-" : "视频-") + row.created;
                name += "." + ext;
            }
            row.name = name;
            db.save(row);
            Network wifi = wifiNetwork(context);
            if (direct == null && wifi == null) {
                row.delay("等待连接 Mac 所在的 Wi-Fi");
                return;
            }
            try (AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(uri, "r")) {
                if (descriptor == null) throw new FileNotFoundException();
                long size = descriptor.getLength();
                if (size < 0) {
                    String length = Audio.queryText(resolver, uri, OpenableColumns.SIZE);
                    if (length != null) size = Long.parseLong(length);
                }
                if (size <= 0) {
                    row.state = Store.SOURCE;
                    row.pause("无法读取文件大小，请先下载原片再分享");
                    return;
                }
                try (InputStream source = descriptor.createInputStream();
                     SSLSocket socket = direct == null ? connect(wifi, settings) : direct.accept(settings)) {
                    transfer(row, source, size, socket, settings.getString("token"), progress);
                }
            }
        } catch (FileNotFoundException | SecurityException | NumberFormatException e) {
            row.state = Store.SOURCE;
            row.pause("请从相册重新分享到 Mac，可接着传");
        } catch (GeneralSecurityException | JSONException | SSLHandshakeException e) {
            row.pause("Mac 配对验证失败，请检查接收端");
        } catch (IOException e) {
            if (!Store.DONE.equals(row.state)) row.delay("请确认 Mac 已唤醒并接入同一 Wi-Fi");
        } finally {
            db.save(row);
            if (Store.DONE.equals(row.state) || Store.SOURCE.equals(row.state)) {
                try { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (SecurityException ignored) {}
            }
        }
    }

    static Network wifiNetwork(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return network;
        }
        return null;
    }

    static SSLSocket connect(Network wifi, JSONObject settings)
            throws IOException, GeneralSecurityException, JSONException {
        Set<InetAddress> addresses = new LinkedHashSet<>();
        try { Collections.addAll(addresses, wifi.getAllByName(settings.getString("host"))); }
        catch (UnknownHostException ignored) {}
        addresses.add(InetAddress.getByName(settings.getString("address")));
        int port = settings.getInt("port");
        for (InetAddress address : addresses) {
            if (!(address instanceof Inet4Address) || !address.isSiteLocalAddress()) continue;
            Socket plain = wifi.getSocketFactory().createSocket();
            try {
                plain.setSendBufferSize(2 * 1024 * 1024);
                plain.connect(new InetSocketAddress(address, port), 3500);
                plain.setSoTimeout(15000);
                return secure(plain,settings);
            } catch (IOException e) {
                plain.close();
                if (e instanceof SSLHandshakeException) throw e;
            }
        }
        throw new ConnectException();
    }

    static SSLSocket secure(Socket plain, JSONObject settings)
            throws IOException, GeneralSecurityException, JSONException {
        byte[] pem = settings.getString("cert").getBytes(StandardCharsets.US_ASCII);
        java.security.cert.Certificate pin = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem));
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("mac", pin);
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trust);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, tm.getTrustManagers(), null);

        SSLSocket sock = (SSLSocket) tls.getSocketFactory().createSocket(
                plain, plain.getInetAddress().getHostAddress(), plain.getPort(), true);
        sock.setUseClientMode(true);
        sock.startHandshake();
        if (!pin.equals(sock.getSession().getPeerCertificates()[0]))
            throw new SSLHandshakeException("Unexpected receiver");
        sock.setSoTimeout(120000);
        return sock;
    }

    static JSONObject read(DataInputStream in) throws IOException, JSONException {
        int length = in.readInt();
        if (length <= 0 || length > 4096) throw new IOException("Invalid reply");
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private static void transfer(Store.Row row, InputStream source, long size,
                                 SSLSocket socket, String token, IntConsumer progress)
            throws IOException, GeneralSecurityException, JSONException {
        DataInputStream reply = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        byte[] buffer = new byte[BLOCK];
        int prefixSize = (int)Math.min(size, BLOCK);
        new DataInputStream(source).readFully(buffer, 0, prefixSize);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(buffer, 0, prefixSize);
        String prefix = Base64.encodeToString(digest.digest(), Base64.NO_WRAP);
        byte[] header = new JSONObject().put("name", row.name).put("size", size)
                .put("prefix", prefix).put("token", token).toString().getBytes(StandardCharsets.UTF_8);
        out.writeInt(header.length);
        out.write(header);
        out.flush();
        JSONObject response = read(reply);
        if (response.has("error")) {
            row.pause(response.getString("error"));
            return;
        }
        long offset = response.getLong("offset");
        if (offset < 0 || offset > size) throw new IOException("Invalid offset");
        long pos = 0;
        while (pos < size) {
            int n = pos == 0 ? prefixSize : source.read(buffer, 0, (int)Math.min(buffer.length, size-pos));
            if (n < 0) throw new FileNotFoundException("Truncated source");
            digest.update(buffer, 0, n);
            int skip = (int)Math.max(0, Math.min(n, offset-pos));
            if (skip < n) out.write(buffer, skip, n-skip);
            pos += n;
            progress.accept((int)(Math.max(pos, offset) * 99 / size));
        }
        out.write(digest.digest());
        out.flush();
        JSONObject result = read(reply);
        if (result.optBoolean("retry")) {
            row.delay("校验未通过，将重新传输");
            return;
        }
        row.title = result.getString("saved");
        row.state = Store.DONE;
        row.pause("");
        progress.accept(100);
    }
}
