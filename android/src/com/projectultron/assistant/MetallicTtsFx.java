package com.projectultron.assistant;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure-Java 16-bit PCM WAV metallic echo DSP (v6.3.0).
 * Mirrors the field manual's ffmpeg filter: aecho=0.8:0.88:12:0.25 (zero FFmpeg bloat!).
 */
public final class MetallicTtsFx {
    private MetallicTtsFx() {}

    /** Apply a subtle metallic comb/echo filter to a 16-bit PCM WAV file in place into dstWav. */
    public static boolean applyMetallicEcho(File srcWav, File dstWav) {
        try {
            byte[] raw = readAll(srcWav);
            if (raw.length < 44) return false;
            // Parse standard RIFF/WAVE header fields
            if (raw[0] != 'R' || raw[1] != 'I' || raw[2] != 'F' || raw[3] != 'F') return false;
            ByteBuffer hdr = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            int channels = hdr.getShort(22) & 0xFFFF;
            int sampleRate = hdr.getInt(24);
            int bitsPerSample = hdr.getShort(34) & 0xFFFF;
            if (bitsPerSample != 16 || sampleRate <= 0 || channels <= 0) return false;

            // Locate "data" chunk cleanly (some Android TTS WAVs include extra chunks)
            int pos = 12;
            int dataOffset = -1;
            int dataLen = 0;
            while (pos + 8 <= raw.length) {
                int cLen = hdr.getInt(pos + 4);
                if (raw[pos] == 'd' && raw[pos + 1] == 'a' && raw[pos + 2] == 't' && raw[pos + 3] == 'a') {
                    dataOffset = pos + 8;
                    dataLen = Math.max(0, Math.min(cLen, raw.length - dataOffset));
                    break;
                }
                pos += 8 + Math.max(0, cLen);
            }
            if (dataOffset < 0 || dataLen < 4) return false;

            int samples = dataLen / 2;
            int delay = Math.max(1, (int) Math.round(sampleRate * channels * 0.014)); // ~14ms metallic slapback
            double inGain = 0.80, outGain = 0.88, decay = 0.28;
            byte[] out = raw.clone();

            short[] dry = new short[samples];
            ByteBuffer inBuf = ByteBuffer.wrap(raw, dataOffset, samples * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) dry[i] = inBuf.getShort();

            ByteBuffer outBuf = ByteBuffer.wrap(out, dataOffset, samples * 2).order(ByteOrder.LITTLE_ENDIAN);
            double prev = 0.0;
            for (int i = 0; i < samples; i++) {
                double s = dry[i];
                double echoed = (i >= delay) ? (inGain * s + decay * dry[i - delay]) : (inGain * s);
                // Mild high-pass tilt for crisp metallic edge
                double hp = echoed - 0.18 * prev;
                prev = echoed;
                int y = (int) Math.round(outGain * hp);
                if (y > 32767) y = 32767;
                else if (y < -32768) y = -32768;
                outBuf.putShort((short) y);
            }

            try (FileOutputStream fos = new FileOutputStream(dstWav)) {
                fos.write(out);
            }
            return dstWav.exists() && dstWav.length() > 44;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }
}
