package io.catusdrop.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import org.json.JSONObject;

/** USB provisioning for signed builds. Only the authorized ADB shell can use this provider. */
public final class PairingProvider extends ContentProvider {
    private static final int SHELL_UID = 2000;
    private static final int LIMIT = 16384;

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (Binder.getCallingUid() != SHELL_UID) throw new SecurityException("ADB shell required");
        String path = uri.getPath();
        if (!"/mac".equals(path) && !"/config".equals(path)) throw new FileNotFoundException();
        File target = new File(getContext().getFilesDir(), path.substring(1) + ".json");
        try {
            if ("r".equals(mode)) {
                // Return a receipt only. No configuration or credential can be read here.
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target.toPath()));
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
                return openPipeHelper(uri, "text/plain", null, hex.toString(), (fd, u, mime, opts, value) -> {
                    try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
                        out.write(value.getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException ignored) {}
                });
            }
            if (!"w".equals(mode) && !"wt".equals(mode)) throw new FileNotFoundException();
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> receive(pipe[0], target), "Pairing").start();
            return pipe[1];
        } catch (Exception e) {
            throw new FileNotFoundException("No pairing receipt");
        }
    }

    private static void receive(ParcelFileDescriptor fd, File target) {
        File temp = null;
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int count;
            while ((count = in.read(buf)) != -1) {
                if (body.size() + count > LIMIT) return;
                body.write(buf, 0, count);
            }
            byte[] data = body.toByteArray();
            JSONObject obj = new JSONObject(new String(data, StandardCharsets.UTF_8));
            if (!obj.getString("token").matches("[A-Za-z0-9_-]{64}")) return;
            if (target.getName().equals("mac.json")) {
                if (obj.getString("host").isEmpty() || obj.getString("address").isEmpty()
                        || obj.getInt("port") < 1 || obj.getInt("port") > 65535
                        || !obj.getString("cert").contains("BEGIN CERTIFICATE")) return;
            } else if (!obj.getString("base_url").startsWith("https://")) return;
            temp = File.createTempFile("pair", ".tmp", target.getParentFile());
            Files.write(temp.toPath(), data);
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
            // The desktop checks the digest. Leave any previous configuration intact.
        } finally {
            if (temp != null) temp.delete();
        }
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}
