package io.catusdrop.app;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

final class Transcoder {
    private static final long CODEC_POLL_US = 5_000;
    private static final long STALL_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(30);
    private static final int EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
    private static final int CONFIG = MediaCodec.BUFFER_FLAG_CODEC_CONFIG;

    private Transcoder() {}

    static void convert(MediaExtractor extractor, MediaFormat input, File target,
                        MessageDigest digest, IntConsumer progress) throws Exception {
        progress.accept(0);
        try (Pipeline pipeline = new Pipeline(extractor, digest, progress, input)) {
            pipeline.run(input, target);
        }
        progress.accept(100);
    }

    private static final class Pipeline implements AutoCloseable {
        private final MediaExtractor extractor;
        private final MessageDigest digest;
        private final IntConsumer progress;
        private final long durationUs;
        private final MediaCodec.BufferInfo decodedInfo = new MediaCodec.BufferInfo();
        private final MediaCodec.BufferInfo encodedInfo = new MediaCodec.BufferInfo();

        private MediaCodec decoder;
        private MediaCodec encoder;
        private MediaMuxer muxer;
        private MediaFormat decodedFormat;
        private int muxerTrack = -1;
        private int pcmIndex = -1;
        private ByteBuffer pcm;
        private int sampleRate;
        private int channelCount;
        private int pcmEncoding;
        private int sourceFrameBytes;
        private int encoderFrameBytes;
        private long firstSampleUs = Long.MIN_VALUE;
        private long firstPcmUs = Long.MIN_VALUE;
        private long pcmStartUs;
        private long pcmEndUs;
        private int lastProgress;
        private boolean decoderInputEnded;
        private boolean decoderOutputEnded;
        private boolean encoderInputEnded;
        private boolean encoderOutputEnded;
        private boolean wroteAudio;

        Pipeline(MediaExtractor extractor, MessageDigest digest, IntConsumer progress,
                 MediaFormat input) {
            this.extractor = extractor;
            this.digest = digest;
            this.progress = progress;
            durationUs = input.containsKey(MediaFormat.KEY_DURATION)
                    ? input.getLong(MediaFormat.KEY_DURATION) : 0;
        }

        void run(MediaFormat input, File target) throws Exception {
            String mime = input.getString(MediaFormat.KEY_MIME);
            if (mime == null || !mime.startsWith("audio/")) {
                throw new IOException("缺少有效的音频轨格式");
            }
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(input, null, null, 0);
            decoder.start();
            muxer = new MediaMuxer(target.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            long lastActivity = System.nanoTime();
            while (!encoderOutputEnded) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("音频转码已中断");
                }
                boolean advanced = drainEncoder();
                advanced |= readPcm();
                advanced |= feedEncoder();
                advanced |= feedDecoder();
                if (advanced) {
                    lastActivity = System.nanoTime();
                } else if (System.nanoTime() - lastActivity >= STALL_TIMEOUT_NS) {
                    throw new IOException("音频转码超时");
                }
            }
            if (!wroteAudio) {
                throw new IOException("未能转换出音频");
            }
            muxer.stop();
        }

        private boolean feedDecoder() throws IOException {
            if (decoderInputEnded) return false;
            int index = decoder.dequeueInputBuffer(CODEC_POLL_US);
            if (index < 0) return false;

            long sampleSize = extractor.getSampleSize();
            if (sampleSize < 0) {
                decoder.queueInputBuffer(index, 0, 0, 0, EOS);
                decoderInputEnded = true;
                return true;
            }

            int sampleFlags = extractor.getSampleFlags();
            if ((sampleFlags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                throw new IOException("无法转换加密音轨");
            }
            ByteBuffer buffer = decoder.getInputBuffer(index);
            if (buffer == null || sampleSize > buffer.capacity()) {
                throw new IOException("音频帧超出解码器缓冲区大小");
            }
            buffer.clear();
            int size = extractor.readSampleData(buffer, 0);
            if (size != sampleSize) throw new IOException("未能完整读取音频帧");
            buffer.position(0);
            buffer.limit(size);
            digest.update(buffer);

            long ptsUs = extractor.getSampleTime();
            int flags = (sampleFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                    ? MediaCodec.BUFFER_FLAG_PARTIAL_FRAME : 0;
            decoder.queueInputBuffer(index, 0, size, ptsUs, flags);
            extractor.advance();

            if (firstSampleUs == Long.MIN_VALUE) firstSampleUs = ptsUs;
            if (durationUs > 0) {
                int percent = (int) Math.min(99, 100.0 * (ptsUs - firstSampleUs) / durationUs);
                if (percent > lastProgress) {
                    lastProgress = percent;
                    progress.accept(percent);
                }
            }
            return true;
        }

        private boolean readPcm() throws IOException {
            if (decoderOutputEnded || pcm != null) return false;
            int index = decoder.dequeueOutputBuffer(decodedInfo, CODEC_POLL_US);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                decodedFormat = decoder.getOutputFormat();
                return true;
            }
            if (index < 0) return false;

            decoderOutputEnded = (decodedInfo.flags & EOS) != 0;
            if (decodedInfo.size == 0 || (decodedInfo.flags & CONFIG) != 0) {
                decoder.releaseOutputBuffer(index, false);
                if (decoderOutputEnded && encoder == null) {
                    throw new IOException("音轨中没有可解码的音频");
                }
                return true;
            }

            if (decodedFormat == null) decodedFormat = decoder.getOutputFormat(index);
            configureEncoder(decodedFormat);
            if (decodedInfo.size % sourceFrameBytes != 0) {
                throw new IOException("解码器输出了不完整的 PCM 帧");
            }
            ByteBuffer output = decoder.getOutputBuffer(index);
            if (output == null) throw new IOException("未能读取解码后的 PCM 数据");
            pcmIndex = index;
            pcm = output.order(ByteOrder.nativeOrder());
            pcm.position(decodedInfo.offset);
            pcm.limit(decodedInfo.offset + decodedInfo.size);
            if (firstPcmUs == Long.MIN_VALUE) firstPcmUs = decodedInfo.presentationTimeUs;
            pcmStartUs = Math.max(pcmEndUs, decodedInfo.presentationTimeUs - firstPcmUs);
            return true;
        }

        private void configureEncoder(MediaFormat format) throws IOException {
            int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ? format.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
            if (rate <= 0 || channels <= 0 || (encoding != AudioFormat.ENCODING_PCM_16BIT
                    && encoding != AudioFormat.ENCODING_PCM_FLOAT)) {
                throw new IOException("无法转换解码器输出的 PCM 格式");
            }
            if (encoder != null) {
                if (sampleRate != rate || channelCount != channels || pcmEncoding != encoding) {
                    throw new IOException("音轨在转码过程中切换了 PCM 格式");
                }
                return;
            }

            sampleRate = rate;
            channelCount = channels;
            pcmEncoding = encoding;
            encoderFrameBytes = channels * Short.BYTES;
            sourceFrameBytes = encoding == AudioFormat.ENCODING_PCM_FLOAT
                    ? channels * Float.BYTES : encoderFrameBytes;

            String mime = MediaFormat.MIMETYPE_AUDIO_AAC;
            MediaFormat aac = MediaFormat.createAudioFormat(mime, rate, channels);
            aac.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            aac.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            encoder = MediaCodec.createEncoderByType(mime);
            int bitratePerChannel = Math.min(channels == 1 ? 96_000 : 80_000,
                    Math.max(24_000, rate * 2));
            int bitrate = encoder.getCodecInfo().getCapabilitiesForType(mime).getAudioCapabilities()
                    .getBitrateRange().clamp(bitratePerChannel * channels);
            aac.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            encoder.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
        }

        private boolean feedEncoder() throws IOException {
            if (encoderInputEnded || (pcm == null && !decoderOutputEnded)) return false;
            int index = encoder.dequeueInputBuffer(CODEC_POLL_US);
            if (index < 0) return false;
            if (pcm == null) {
                encoder.queueInputBuffer(index, 0, 0, pcmEndUs, EOS);
                encoderInputEnded = true;
                return true;
            }

            ByteBuffer target = encoder.getInputBuffer(index);
            if (target == null) throw new IOException("未能获取 AAC 编码器的输入缓冲区");
            target.order(ByteOrder.nativeOrder());
            int frames = Math.min(pcm.remaining() / sourceFrameBytes, target.capacity() / encoderFrameBytes);
            if (frames == 0) throw new IOException("编码器缓冲区无法容纳一个 PCM 帧");
            int previousFrames = (pcm.position() - decodedInfo.offset) / sourceFrameBytes;
            target.clear();
            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                for (int i = 0; i < frames * channelCount; i++) {
                    int sample = Math.round(pcm.getFloat() * 32768);
                    target.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, sample)));
                }
            } else {
                int limit = pcm.limit();
                pcm.limit(pcm.position() + frames * sourceFrameBytes);
                target.put(pcm);
                pcm.limit(limit);
            }
            long ptsUs = pcmStartUs + previousFrames * 1_000_000L / sampleRate;
            pcmEndUs = pcmStartUs + (previousFrames + frames) * 1_000_000L / sampleRate;
            encoder.queueInputBuffer(index, 0, target.position(), ptsUs, 0);
            if (!pcm.hasRemaining()) {
                decoder.releaseOutputBuffer(pcmIndex, false);
                pcm = null;
                pcmIndex = -1;
            }
            return true;
        }

        private boolean drainEncoder() throws IOException {
            if (encoder == null) return false;
            int index = encoder.dequeueOutputBuffer(encodedInfo, CODEC_POLL_US);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerTrack >= 0) throw new IOException("AAC 编码器在写入后切换了格式");
                muxerTrack = muxer.addTrack(encoder.getOutputFormat());
                muxer.start();
                return true;
            }
            if (index < 0) return false;

            try {
                encoderOutputEnded = (encodedInfo.flags & EOS) != 0;
                if (encodedInfo.size > 0 && (encodedInfo.flags & CONFIG) == 0) {
                    if (muxerTrack < 0) throw new IOException("AAC 编码器未提供音轨格式");
                    encodedInfo.flags &= ~EOS;
                    muxer.writeSampleData(muxerTrack, encoder.getOutputBuffer(index), encodedInfo);
                    wroteAudio = true;
                }
            } finally {
                encoder.releaseOutputBuffer(index, false);
            }
            return true;
        }

        @Override
        public void close() {
            try {
                if (muxer != null) muxer.release();
            } finally {
                try {
                    if (encoder != null) encoder.release();
                } finally {
                    if (decoder != null) decoder.release();
                }
            }
        }
    }
}
