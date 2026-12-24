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
                .put("relevance", 7));
            start = end;
            idx++;
        }
        return arr;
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
