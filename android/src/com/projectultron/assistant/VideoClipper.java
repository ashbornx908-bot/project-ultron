package com.projectultron.assistant;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure Android SDK lossless MP4 Video Clipper & Audio Extractor (v4.0.0).
 * Uses MediaExtractor + MediaMuxer + MediaMetadataRetriever (zero FFmpeg bloat, 100% offline).
 */
public final class VideoClipper {
    private static final int BUF_SIZE = 1024 * 1024; // 1 MB sample buffer

    private VideoClipper() {}

    public static JSONObject inspectVideo(Context ctx, Uri uri) throws Exception {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String wStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rotStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            String mime = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            long durMs = durStr != null ? Long.parseLong(durStr) : 0L;
            int w = wStr != null ? Integer.parseInt(wStr) : 0;
            int h = hStr != null ? Integer.parseInt(hStr) : 0;
            int rot = rotStr != null ? Integer.parseInt(rotStr) : 0;

            return new JSONObject()
                .put("duration_sec", Math.round((durMs / 1000.0) * 10.0) / 10.0)
                .put("duration_ms", durMs)
                .put("width", w)
                .put("height", h)
                .put("rotation", rot)
                .put("mime", mime == null ? "video/mp4" : mime)
                .put("is_vertical", (rot == 90 || rot == 270) ? (w > h) : (h > w));
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    /** Generate candidate short-form clip segments (e.g. 30s or 60s chunks) from total duration. */
    public static JSONArray suggestClips(double totalSec, int chunkSec) throws Exception {
        JSONArray arr = new JSONArray();
        if (totalSec <= 0 || chunkSec <= 0) return arr;
        double start = 0.0;
        int idx = 1;
        while (start < totalSec && idx <= 20) {
            double end = Math.min(totalSec, start + chunkSec);
            if (end - start < 2.0 && idx > 1) break;
            arr.put(new JSONObject()
                .put("id", "clip_" + idx)
                .put("label", "Clip #" + idx + (idx == 1 ? " (Opening Hook)" : ""))
                .put("start_sec", Math.round(start * 10.0) / 10.0)
                .put("end_sec", Math.round(end * 10.0) / 10.0)
                .put("hook", idx == 1 ? 8 : 6)
                .put("pacing", 7)
                .put("clarity", 7)
                .put("relevance", 7)
                .put("energy", 0.5));
            start = end;
            idx++;
        }
        return arr;
    }

    /**
     * Viral Clip Radar (v5.0.0): Decodes audio track via MediaCodec PCM to compute real RMS
     * energy per 1-second bucket (capped at first 180s for speed) and auto-ranks energetic windows!
     */
    public static JSONArray detectAudioHighlights(Context ctx, Uri uri, double totalSec, int chunkSec) {
        try {
            int maxSec = (int) Math.min(180, Math.ceil(totalSec));
            if (maxSec <= 2) return suggestClips(totalSec, chunkSec);

            double[] secSumSq = new double[maxSec];
            int[] secSamples = new int[maxSec];

            MediaExtractor extractor = new MediaExtractor();
            MediaCodec codec = null;
            try {
                extractor.setDataSource(ctx, uri, null);
                int audioTrack = -1;
                MediaFormat audioFmt = null;
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat fmt = extractor.getTrackFormat(i);
                    String mime = fmt.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        audioTrack = i;
                        audioFmt = fmt;
                        break;
                    }
                }
                if (audioTrack < 0 || audioFmt == null) {
                    return suggestClips(totalSec, chunkSec);
                }

                extractor.selectTrack(audioTrack);
                String mime = audioFmt.getString(MediaFormat.KEY_MIME);
                codec = MediaCodec.createDecoderByType(mime);
                codec.configure(audioFmt, null, null, 0);
                codec.start();

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean inputDone = false;
                boolean outputDone = false;
                long limitUs = maxSec * 1_000_000L;

                while (!outputDone) {
                    if (!inputDone) {
                        int inIdx = codec.dequeueInputBuffer(5000);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                int sz = extractor.readSampleData(inBuf, 0);
                                long pts = extractor.getSampleTime();
                                if (sz < 0 || pts > limitUs) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, sz, pts, 0);
                                    extractor.advance();
                                }
                            }
                        }
                    }
                    int outIdx = codec.dequeueOutputBuffer(info, 5000);
                    if (outIdx >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                        }
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size >= 2) {
                            int sec = (int) Math.max(0, Math.min(maxSec - 1, info.presentationTimeUs / 1_000_000L));
                            outBuf.position(info.offset);
                            int limit = Math.min(info.offset + info.size, outBuf.capacity());
                            int step = 8; // subsample for speed on mobile CPUs
                            for (int p = info.offset; p + 1 < limit; p += step * 2) {
                                short sample = (short) ((outBuf.get(p) & 0xFF) | (outBuf.get(p + 1) << 8));
                                double norm = sample / 32768.0;
                                secSumSq[sec] += norm * norm;
                                secSamples[sec]++;
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                        break;
                    }
                }
            } finally {
                try { extractor.release(); } catch (Exception ignored) {}
                if (codec != null) {
                    try { codec.stop(); } catch (Exception ignored) {}
                    try { codec.release(); } catch (Exception ignored) {}
                }
            }

            double[] rms = new double[maxSec];
            double maxRms = 1e-6;
            for (int s = 0; s < maxSec; s++) {
                rms[s] = secSamples[s] > 0 ? Math.sqrt(secSumSq[s] / secSamples[s]) : 0.0;
                if (rms[s] > maxRms) maxRms = rms[s];
            }

            JSONArray chunks = suggestClips(totalSec, chunkSec);
            java.util.List<JSONObject> list = new java.util.ArrayList<>();
            for (int i = 0; i < chunks.length(); i++) {
                JSONObject c = chunks.getJSONObject(i);
                int s0 = Math.max(0, Math.min(maxSec - 1, (int) Math.floor(c.optDouble("start_sec", 0))));
                int s1 = Math.max(s0 + 1, Math.min(maxSec, (int) Math.ceil(c.optDouble("end_sec", chunkSec))));
                double sum = 0.0, peak = 0.0;
                int cnt = 0;
                for (int s = s0; s < s1; s++) {
                    sum += rms[s];
                    if (rms[s] > peak) peak = rms[s];
                    cnt++;
                }
                double avgNorm = cnt > 0 ? (sum / cnt) / maxRms : 0.5;
                double peakNorm = peak / maxRms;
                int hookScore = Math.max(4, Math.min(10, (int) Math.round(4 + peakNorm * 6)));
                int paceScore = Math.max(4, Math.min(10, (int) Math.round(4 + avgNorm * 6)));
                c.put("hook", hookScore);
                c.put("pacing", paceScore);
                c.put("energy", Math.round(peakNorm * 100.0) / 100.0);
                c.put("label", "Clip #" + (i + 1) + (peakNorm >= 0.85 ? " [PEAK]" : ""));
                list.add(c);
            }
            java.util.Collections.sort(list, (a, b) -> Double.compare(
                b.optDouble("hook", 0) * 0.6 + b.optDouble("pacing", 0) * 0.4,
                a.optDouble("hook", 0) * 0.6 + a.optDouble("pacing", 0) * 0.4
            ));
            JSONArray ranked = new JSONArray();
            for (JSONObject item : list) ranked.put(item);
            return ranked;
        } catch (Exception e) {
            try { return suggestClips(totalSec, chunkSec); } catch (Exception ignored) { return new JSONArray(); }
        }
    }

    /** Extract a sharp JPEG video frame at timeSec as a base64 data URL for PHOTO thumbnail studio. */
    public static String extractThumbnailFrameDataUrl(Context ctx, Uri uri, double timeSec) throws Exception {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            long timeUs = (long) (Math.max(0.0, timeSec) * 1_000_000L);
            android.graphics.Bitmap bmp = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (bmp == null) throw new IllegalStateException("Could not extract video frame.");
            if (bmp.getWidth() > 1080) {
                int nh = Math.max(1, (int) (bmp.getHeight() * (1080f / bmp.getWidth())));
                bmp = android.graphics.Bitmap.createScaledBitmap(bmp, 1080, nh, true);
            }
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, baos);
            return "data:image/jpeg;base64," + android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP);
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    /**
     * Losslessly trim video (or extract audio-only M4A when audioOnly=true)
     * from startSec to endSec and write into outUri via ContentResolver.
     */
    public static JSONObject trimToUri(
        Context ctx,
        Uri inputUri,
        Uri outputUri,
        double startSec,
        double endSec,
        boolean audioOnly
    ) throws Exception {
        long startUs = (long) (Math.max(0.0, startSec) * 1_000_000L);
        long endUs = (long) (Math.max(startSec + 0.5, endSec) * 1_000_000L);

        File tempOut = new File(ctx.getCacheDir(), audioOnly ? "ultron_extract.m4a" : "ultron_clip.mp4");
        if (tempOut.exists()) tempOut.delete();

        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        long bytesWritten = 0L;
        int samplesCopied = 0;

        try {
            extractor.setDataSource(ctx, inputUri, null);
            int trackCount = extractor.getTrackCount();
            Map<Integer, Integer> trackMap = new HashMap<>();

            muxer = new MediaMuxer(tempOut.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int degrees = 0;
            try {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                mmr.setDataSource(ctx, inputUri);
                String rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if (rot != null) degrees = Integer.parseInt(rot);
                mmr.release();
            } catch (Exception ignored) {}
            if (!audioOnly && degrees > 0) {
                muxer.setOrientationHint(degrees);
            }

            for (int i = 0; i < trackCount; i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                boolean keep = audioOnly ? mime.startsWith("audio/") : (mime.startsWith("video/") || mime.startsWith("audio/"));
                if (keep) {
                    extractor.selectTrack(i);
                    trackMap.put(i, muxer.addTrack(fmt));
                }
            }
            if (trackMap.isEmpty()) {
                throw new IllegalArgumentException(audioOnly ? "No audio track found in video." : "No compatible video/audio tracks found.");
            }

            muxer.start();
            ByteBuffer buffer = ByteBuffer.allocate(BUF_SIZE);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            if (startUs > 0) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            }

            long firstPtsUs = -1L;
            while (true) {
                info.offset = 0;
                info.size = extractor.readSampleData(buffer, 0);
                if (info.size < 0) break;

                long ptsUs = extractor.getSampleTime();
                if (ptsUs < 0) break;
                if (ptsUs > endUs) break;

                int trackIdx = extractor.getSampleTrackIndex();
                Integer dstTrack = trackMap.get(trackIdx);
                if (dstTrack != null) {
                    if (firstPtsUs < 0) firstPtsUs = ptsUs;
                    info.presentationTimeUs = Math.max(0L, ptsUs - firstPtsUs);
                    int sampleFlags = extractor.getSampleFlags();
                    info.flags = ((sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME
                        : 0;
                    muxer.writeSampleData(dstTrack, buffer, info);
                    samplesCopied++;
                }
                extractor.advance();
            }

            muxer.stop();
            muxer.release();
            muxer = null;

            try (FileInputStream fis = new FileInputStream(tempOut);
                 OutputStream os = ctx.getContentResolver().openOutputStream(outputUri)) {
                if (os == null) throw new IllegalStateException("Could not open destination file.");
                byte[] copyBuf = new byte[16384];
                int n;
                while ((n = fis.read(copyBuf)) != -1) {
                    os.write(copyBuf, 0, n);
                    bytesWritten += n;
                }
            }
            return new JSONObject()
                .put("ok", true)
                .put("mode", audioOnly ? "audio_m4a" : "video_mp4")
                .put("samples", samplesCopied)
                .put("bytes", bytesWritten)
                .put("start_sec", startSec)
                .put("end_sec", endSec);
        } finally {
            try { extractor.release(); } catch (Exception ignored) {}
            if (muxer != null) { try { muxer.release(); } catch (Exception ignored) {} }
            if (tempOut.exists()) tempOut.delete();
        }
    }
}
