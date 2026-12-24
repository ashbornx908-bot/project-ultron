package com.projectultron.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import org.json.JSONArray;
import java.util.Locale;

/**
 * On-Device Acoustic Owner Voiceprint Verifier (v6.0.0, Blueprint Part 3).
 *
 * Extracts a 20-dimensional normalized voice feature vector (no raw room audio saved!):
 *  - 16 log-energy spectral band bins (100 Hz – 4000 Hz) via Goertzel DFT filters
 *  - Zero-crossing rate mean & variance
 *  - Autocorrelation pitch proxy (75 Hz – 350 Hz)
 *  - Crest factor (peak / RMS energy)
 *
 * Honest limit: deters casual other voices locally on-device; not banking-grade biometrics.
 * Turning Owner Voice Lock OFF strictly requires device fingerprint/screen lock or PIN.
 */
public final class SpeakerLock {
    public static final int SAMPLE_RATE = 16000;
    public static final int VECTOR_DIM = 20;
    private static final double[] BAND_FREQS = new double[]{
        125, 180, 240, 320, 420, 540, 680, 850,
        1050, 1300, 1600, 1950, 2350, 2800, 3300, 3850
    };

    private SpeakerLock() {}

    /** Record ~durationMs of mono 16kHz PCM audio and return a 20-dim voiceprint vector (or null if silent/error). */
    public static double[] recordVoiceprint(int durationMs) {
        int minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuf <= 0) return null;
        int totalSamples = (SAMPLE_RATE * Math.max(800, durationMs)) / 1000;
        short[] samples = new short[totalSamples];

        AudioRecord rec = null;
        try {
            rec = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf * 2, 4096)
            );
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                return null;
            }
            rec.startRecording();
            int offset = 0;
            while (offset < totalSamples) {
                int read = rec.read(samples, offset, Math.min(1024, totalSamples - offset));
                if (read <= 0) break;
                offset += read;
            }
            try { rec.stop(); } catch (Exception ignored) {}
            if (offset < SAMPLE_RATE / 3) return null;
            return extractFeatures(samples, offset);
        } catch (Exception e) {
            return null;
        } finally {
            if (rec != null) {
                try { rec.release(); } catch (Exception ignored) {}
            }
        }
    }

    /** Extract normalized 20-dim voiceprint vector strictly from voiced frames (ignores silence). */
    public static double[] extractFeatures(short[] pcm, int length) {
        int frameSize = 512; // 32 ms frames
        int hop = 256;
        double[] bandSums = new double[16];
        double zcrSum = 0.0, zcrSqSum = 0.0;
        double pitchSum = 0.0;
        double crestSum = 0.0;
        int voicedFrames = 0;

        double[] frame = new double[frameSize];
        for (int start = 0; start + frameSize <= length; start += hop) {
            double sumSq = 0.0;
            double peak = 0.0;
            int zc = 0;
            double prev = 0.0;
            for (int i = 0; i < frameSize; i++) {
                double v = pcm[start + i] / 32768.0;
                frame[i] = v;
                sumSq += v * v;
                double av = Math.abs(v);
                if (av > peak) peak = av;
                if (i > 0 && ((prev >= 0 && v < 0) || (prev < 0 && v >= 0))) zc++;
                prev = v;
            }
            double rms = Math.sqrt(sumSq / frameSize);
            if (rms < 0.015) continue; // skip silence / low background hiss

            // Apply Hann window before Goertzel spectral bands
            for (int i = 0; i < frameSize; i++) {
                double win = 0.5 * (1.0 - Math.cos((2.0 * Math.PI * i) / (frameSize - 1)));
                frame[i] *= win;
            }
            for (int b = 0; b < 16; b++) {
                double pwr = goertzelPower(frame, frameSize, BAND_FREQS[b], SAMPLE_RATE);
                bandSums[b] += Math.log1p(pwr * 100.0);
            }
            double zcr = (double) zc / frameSize;
            zcrSum += zcr;
            zcrSqSum += zcr * zcr;
            crestSum += (peak / (rms + 1e-6));
            pitchSum += estimatePitchNormalized(frame, frameSize, SAMPLE_RATE);
            voicedFrames++;
        }

        if (voicedFrames < 3) return null; // not enough speech detected

        double[] vec = new double[VECTOR_DIM];
        double bandMean = 0.0;
        for (int b = 0; b < 16; b++) {
            vec[b] = bandSums[b] / voicedFrames;
            bandMean += vec[b];
        }
        bandMean /= 16.0;
        // Subtract mean across bands for volume/distance invariance
        for (int b = 0; b < 16; b++) vec[b] -= bandMean;

        double zMean = zcrSum / voicedFrames;
        double zVar = Math.max(0.0, (zcrSqSum / voicedFrames) - (zMean * zMean));
        vec[16] = zMean * 10.0;
        vec[17] = Math.sqrt(zVar) * 10.0;
        vec[18] = (pitchSum / voicedFrames) * 2.0;
        vec[19] = Math.min(4.0, (crestSum / voicedFrames) * 0.5);

        return normalize(vec);
    }

    private static double goertzelPower(double[] buf, int n, double freq, int sampleRate) {
        double k = (n * freq) / sampleRate;
        double omega = (2.0 * Math.PI * k) / n;
        double coeff = 2.0 * Math.cos(omega);
        double q0 = 0.0, q1 = 0.0, q2 = 0.0;
        for (int i = 0; i < n; i++) {
            q0 = coeff * q1 - q2 + buf[i];
            q2 = q1;
            q1 = q0;
        }
        double mag2 = q1 * q1 + q2 * q2 - q1 * q2 * coeff;
        return Math.max(0.0, mag2) / (n * n);
    }

    /** Normalized autocorrelation pitch proxy in 75 Hz – 350 Hz range (0..1). */
    private static double estimatePitchNormalized(double[] buf, int n, int sampleRate) {
        int minLag = sampleRate / 350;
        int maxLag = Math.min(n / 2, sampleRate / 75);
        double best = -1.0;
        int bestLag = minLag;
        for (int lag = minLag; lag <= maxLag; lag += 2) {
            double sum = 0.0;
            for (int i = 0; i < n - lag; i++) sum += buf[i] * buf[i + lag];
            if (sum > best) { best = sum; bestLag = lag; }
        }
        double hz = (double) sampleRate / bestLag;
        return Math.max(0.0, Math.min(1.0, (hz - 75.0) / 275.0));
    }

    private static double[] normalize(double[] v) {
        double s = 0.0;
        for (double x : v) s += x * x;
        double norm = Math.sqrt(s);
        if (norm > 1e-9) {
            for (int i = 0; i < v.length; i++) v[i] /= norm;
        }
        return v;
    }

    public static double cosineSimilarity(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length) return 0.0;
        double dot = 0.0, na = 0.0, nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na < 1e-9 || nb < 1e-9) return 0.0;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    public static String encode(double[] v) {
        JSONArray arr = new JSONArray();
        try { for (double x : v) arr.put(Math.round(x * 10000.0) / 10000.0); } catch (Exception ignored) {}
        return arr.toString();
    }

    public static double[] decode(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            JSONArray arr = new JSONArray(s);
            double[] out = new double[arr.length()];
            for (int i = 0; i < arr.length(); i++) out[i] = arr.getDouble(i);
            return out;
        } catch (Exception e) { return null; }
    }

    public static String formatScore(double sim) {
        return String.format(Locale.US, "%.0f%%", Math.max(0.0, Math.min(1.0, sim)) * 100.0);
    }
}
