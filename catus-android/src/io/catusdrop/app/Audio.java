package io.catusdrop.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.function.IntConsumer;

final class Audio {
    private static final DateTimeFormatter COMPACT_DATE = new DateTimeFormatterBuilder()
            .appendPattern("uuuuMMdd'T'HHmmss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).optionalEnd()
            .appendOffset("+HHmm", "Z")
            .toFormatter().withResolverStyle(ResolverStyle.STRICT);

    private Audio() {}

    static final class Problem extends IOException {
        Problem(String message) { super(message); }
        Problem(String message, Throwable cause) { super(message, cause); }
    }

    static void extract(Context context, Store.Row row, IntConsumer progress) throws Exception {
        Uri uri = Uri.parse(row.uri);
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null) {
            throw new Problem("请在原应用重新分享录音或视频");
        }

        IntConsumer report = progress == null ? ignored -> {} : progress;
        report.accept(0);
        ContentResolver resolver = context.getContentResolver();
        File destination = row.file(context);
        MediaExtractor extractor = new MediaExtractor();
        File temporary = null;
        try {
            String name = queryText(resolver, uri, OpenableColumns.DISPLAY_NAME);
            row.name = name == null || name.trim().isEmpty() ? "文件" : name;
            openMedia(resolver, uri, extractor);
            MediaFormat track = selectAudioTrack(extractor, row);
            if (name == null || name.trim().isEmpty()) row.name = "audio".equals(row.sourceType) ? "录音" : "视频";
            String mime = track.getString(MediaFormat.KEY_MIME);
            long duration = track.containsKey(MediaFormat.KEY_DURATION)
                    ? Math.max(0L, track.getLong(MediaFormat.KEY_DURATION)) : 0L;
            OffsetDateTime captured = captureTime(resolver, uri);

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Preserve pre-upgrade video hashes, including for tasks already completed.
            String namespace = "audio".equals(row.sourceType) ? "Catus recording v1\0" : "Catus audio v1\0";
            digest.update(namespace.getBytes(StandardCharsets.UTF_8));
            putLong(digest, duration);
            putLong(digest, captured == null ? 0L : captured.toInstant().toEpochMilli());
            byte[] codec = mime.getBytes(StandardCharsets.UTF_8);
            putLong(digest, codec.length);
            digest.update(codec);

            temporary = File.createTempFile("catus-audio-", ".m4a", destination.getParentFile());
            IntConsumer converting = value -> report.accept(Math.max(0, Math.min(99, value)));
            if (MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime)) {
                remuxAac(extractor, track, temporary, digest, duration, converting);
            } else {
                Transcoder.convert(extractor, track, temporary, digest, converting);
            }
            if (temporary.length() == 0) throw new Problem("文件里没有可导出的声音");
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();

            String hash = hex(digest.digest());
            String capturedText = (captured == null ? OffsetDateTime.now() : captured)
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            Files.move(temporary.toPath(), destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            row.captured = capturedText;
            row.hash = hash;
        } finally {
            try {
                extractor.release();
            } finally {
                if (temporary != null) temporary.delete();
            }
        }
        report.accept(100);
    }

    private static void openMedia(ContentResolver resolver, Uri uri, MediaExtractor extractor)
            throws Problem {
        try (AssetFileDescriptor source = resolver.openAssetFileDescriptor(uri, "r")) {
            if (source == null) throw new IOException();
            extractor.setDataSource(source);
        } catch (SecurityException e) {
            throw new Problem("文件读取权限已失效，请重新分享", e);
        } catch (IOException | IllegalArgumentException e) {
            throw new Problem("无法读取文件，请确认能正常播放后重新分享", e);
        }
    }

    private static MediaFormat selectAudioTrack(MediaExtractor extractor, Store.Row row) throws Problem {
        boolean video = false;
        int audio = -1;
        MediaFormat track = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null) continue;
            if (mime.startsWith("video/")) video = true;
            if (audio < 0 && mime.startsWith("audio/")) {
                audio = i;
                track = format;
            }
        }
        row.sourceType = video ? "video" : "audio";
        if (audio < 0) throw new Problem(video ? "这段视频没有音轨" : "找不到可读取的音频，请重新选择录音");
        extractor.selectTrack(audio);
        if (extractor.getSampleSize() < 0) throw new Problem("音轨里没有声音数据");
        return track;
    }

    private static void remuxAac(MediaExtractor extractor, MediaFormat input, File target,
                                 MessageDigest digest, long duration, IntConsumer progress)
            throws IOException, InterruptedException {
        for (int i = 0; input.containsKey("csd-" + i); i++) {
            ByteBuffer config = input.getByteBuffer("csd-" + i).duplicate();
            putLong(digest, config.remaining());
            digest.update(config);
        }
        putLong(digest, -1L);

        ByteBuffer buffer = ByteBuffer.allocateDirect(16 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long firstTime = extractor.getSampleTime();
        int lastProgress = 0;
        boolean wroteSample = false;
        MediaMuxer muxer = new MediaMuxer(target.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            int outputTrack = muxer.addTrack(input);
            muxer.start();
            for (long size = extractor.getSampleSize(); size >= 0; size = extractor.getSampleSize()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                int flags = extractor.getSampleFlags();
                if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                    throw new Problem("音轨受保护，无法导出");
                }
                if ((flags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0 || size > 8L * 1024 * 1024) {
                    throw new Problem("AAC 音轨格式无法直接导出");
                }
                if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect((int) size);
                if (size > 0) {
                    buffer.clear();
                    int count = extractor.readSampleData(buffer, 0);
                    if (count != size) throw new Problem("读取音轨时中断，请重新分享原文件");
                    long timestamp = extractor.getSampleTime() - firstTime;
                    buffer.position(0);
                    buffer.limit(count);
                    putLong(digest, count);
                    digest.update(buffer.duplicate());
                    int muxerFlags = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    info.set(0, count, timestamp, muxerFlags);
                    muxer.writeSampleData(outputTrack, buffer, info);
                    wroteSample = true;

                    if (duration > 0) {
                        int percent = (int) Math.min(99, 100.0 * timestamp / duration);
                        if (percent > lastProgress) {
                            progress.accept(percent);
                            lastProgress = percent;
                        }
                    }
                }
                if (!extractor.advance()) break;
            }
            if (!wroteSample) throw new Problem("音轨里没有声音数据");
            muxer.stop();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new Problem("AAC 音轨无法导出", e);
        } finally {
            // Some Android releases attempt to stop a started muxer during release.
            try { muxer.release(); } catch (IllegalStateException ignored) {}
        }
    }

    private static OffsetDateTime captureTime(ContentResolver resolver, Uri uri) {
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try (AssetFileDescriptor source = resolver.openAssetFileDescriptor(uri, "r")) {
            if (source != null) {
                long length = source.getDeclaredLength();
                if (length < 0) {
                    metadata.setDataSource(source.getFileDescriptor());
                } else {
                    metadata.setDataSource(source.getFileDescriptor(), source.getStartOffset(), length);
                }
                OffsetDateTime date = parseDate(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
                if (date != null) return date;
            }
        } catch (IOException | RuntimeException ignored) {
        } finally {
            try { metadata.release(); } catch (IOException | RuntimeException ignored) {}
        }

        if (!MediaStore.AUTHORITY.equals(uri.getAuthority())) return null;
        String dateTaken = queryText(resolver, uri, MediaStore.MediaColumns.DATE_TAKEN);
        if (dateTaken == null) return null;
        try {
            OffsetDateTime date = Instant.ofEpochMilli(Long.parseLong(dateTaken)).atOffset(ZoneOffset.UTC);
            return usableDate(date);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static OffsetDateTime parseDate(String value) {
        if (value == null) return null;
        String date = value.trim();
        try {
            return usableDate(OffsetDateTime.parse(date, COMPACT_DATE));
        } catch (DateTimeParseException ignored) {
            try {
                String isoDate = date.replace(' ', 'T')
                        .replaceFirst("([+-][0-9]{2})([0-9]{2})$", "$1:$2");
                return usableDate(OffsetDateTime.parse(isoDate, DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            } catch (DateTimeParseException invalid) {
                return null;
            }
        }
    }

    private static OffsetDateTime usableDate(OffsetDateTime date) {
        return date.getYear() <= 9999 && date.toInstant().isAfter(Instant.EPOCH) ? date : null;
    }

    static String queryText(ContentResolver resolver, Uri uri, String column) {
        try (Cursor cursor = resolver.query(uri, new String[] {column}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            int index = cursor.getColumnIndex(column);
            return index >= 0 ? cursor.getString(index) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void putLong(MessageDigest digest, long value) {
        for (int shift = 56; shift >= 0; shift -= 8) digest.update((byte) (value >>> shift));
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value & 0xff) >>> 4, 16));
            result.append(Character.forDigit(value & 0xf, 16));
        }
        return result.toString();
    }
}
