package com.projectultron.assistant;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-duplex Gemini Multimodal Live API Client (v6.6.0).
 * Speaks Google's BidiGenerateContent WebSocket protocol directly:
 *  - Default GA model: models/gemini-live-1 (also supports gemini-4-live, gemini-3.8-live, gemini-3.8-live-extended-thinking)
 *  - Input audio: 16 kHz mono 16-bit PCM (100 ms chunks = 3200 bytes) + hardware AEC/NS
 *  - Output audio: 24 kHz mono 16-bit PCM streamed directly to AudioTrack
 *  - Instant barge-in (server interrupted signal + local RMS VAD flush)
 *  - Camera & Screen JPEG frames (~1 fps) via realtimeInput.video
 *  - Seamless Talk <-> Type switching via realtimeInput.text
 *  - Dual-side live transcripts (inputTranscription + outputTranscription)
 *  - Function calling (Ultron's 22 native tools) + optional Google Search grounding
 *  - API key stays strictly inside Java memory (never exposed to WebView JS)
 */
public final class GeminiLiveClient {
    public static final int INPUT_SAMPLE_RATE = 16000;
    public static final int OUTPUT_SAMPLE_RATE = 24000;
    public static final int PCM_CHUNK_BYTES = 3200; // 100 ms @ 16kHz, 16-bit mono

    public interface Callback {
        void onState(String state, String detail);
        void onTranscript(String role, String text, boolean finalChunk);
        void onAudioLevel(float micLevel, float aiLevel);
        void onToolCall(String name, JSONObject args);
        void onError(String message, boolean suggestFallback);
        void onClosed(String reason);
        JSONObject executeTool(String name, JSONObject args);
    }

    public static final class Config {
        public String apiKey = "";
        public String model = "gemini-live-1";
        public String voice = "Charon";
        public String systemInstruction = "";
        public JSONArray functionDeclarations = new JSONArray();
        public boolean googleSearch = true;
        public boolean autoBargeIn = true;
    }

    private final Config cfg;
    private final Callback cb;
    private final ExecutorService sendPool = Executors.newSingleThreadExecutor();
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean setupDone = new AtomicBoolean(false);
    private final AtomicBoolean muted = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean aiSpeaking = new AtomicBoolean(false);

    private TinyWebSocket ws;
    private AudioRecord recorder;
    private AudioTrack player;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor ns;
    private Thread micThread;

    private volatile long lastAiAudioMs = 0L;
    private volatile long lastLevelEmitMs = 0L;
    private volatile int bargeFrames = 0;

    public GeminiLiveClient(Config cfg, Callback cb) {
        this.cfg = cfg;
        this.cb = cb;
    }

    public boolean isActive() {
        return active.get();
    }

    public boolean isReady() {
        return active.get() && setupDone.get() && ws != null && ws.isOpen();
    }

    public void setMuted(boolean m) {
        muted.set(m);
        if (cb != null) cb.onState(m ? "muted" : (paused.get() ? "paused" : "listening"),
            m ? "Mic muted" : "Listening");
    }

    public void setPaused(boolean p) {
        paused.set(p);
        if (p) interruptPlayback();
        if (cb != null) cb.onState(p ? "paused" : "listening", p ? "Live paused" : "Live resumed");
    }

    public void start() {
        if (active.getAndSet(true)) return;
        setupDone.set(false);
        if (cb != null) cb.onState("connecting", "Connecting to " + cfg.model + "...");
        try {
            String url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + cfg.apiKey;
            ws = new TinyWebSocket(URI.create(url), new TinyWebSocket.Listener() {
                @Override
                public void onOpen() {
                    sendSetup();
                }

                @Override
                public void onMessage(String text) {
                    handleServerMessage(text);
                }

                @Override
                public void onClosed(int code, String reason) {
                    boolean wasActive = active.getAndSet(false);
                    setupDone.set(false);
                    teardownAudio();
                    if (wasActive && cb != null) {
                        String msg = (reason != null && !reason.isEmpty()) ? (code + ": " + reason) : ("Closed (" + code + ")");
                        if (code == 1007 || code == 1008 || code == 1006) {
                            cb.onError("Live session closed (" + SafetyGate.redactSecrets(msg) + ")", true);
                        }
                        cb.onClosed(msg);
                    }
                }

                @Override
                public void onError(Throwable error) {
                    if (cb != null && active.get()) {
                        cb.onError("Live WSS error: " + SafetyGate.redactSecrets(error.getMessage()), true);
                    }
                }
            });
            ws.connectAsync();
        } catch (Exception e) {
            active.set(false);
            if (cb != null) cb.onError("Failed to open Live API: " + SafetyGate.redactSecrets(e.getMessage()), true);
        }
    }

    public void stop() {
        boolean was = active.getAndSet(false);
        setupDone.set(false);
        teardownAudio();
        TinyWebSocket w = ws;
        ws = null;
        if (w != null) {
            try { w.close(1000, "User ended live session"); } catch (Exception ignored) {}
        }
        try { sendPool.shutdownNow(); } catch (Exception ignored) {}
        if (was && cb != null) cb.onClosed("Ended");
    }

    public void sendText(final String text) {
        if (text == null || text.trim().isEmpty() || !isReady()) return;
        sendRaw(buildTextInputJson(text.trim()));
    }

    public void sendVideoFrame(final byte[] jpegBytes) {
        if (jpegBytes == null || jpegBytes.length == 0 || !isReady() || paused.get()) return;
        sendRaw(buildVideoInputJson(Base64.encodeToString(jpegBytes, Base64.NO_WRAP)));
    }

    public void interruptPlayback() {
        aiSpeaking.set(false);
        AudioTrack at = player;
        if (at != null) {
            try {
                at.pause();
                at.flush();
                at.play();
            } catch (Exception ignored) {}
        }
        if (cb != null && active.get() && !paused.get()) {
            cb.onState(muted.get() ? "muted" : "listening", "Interrupted — listening");
        }
    }

    private void sendSetup() {
        try {
            String json = buildSetupJson(cfg.model, cfg.voice, cfg.systemInstruction, cfg.functionDeclarations, cfg.googleSearch);
            sendRaw(json);
        } catch (Exception e) {
            if (cb != null) cb.onError("Setup payload error: " + e.getMessage(), true);
            stop();
        }
    }

    private void sendRaw(final String json) {
        final TinyWebSocket w = ws;
        if (w == null || !w.isOpen()) return;
        try {
            sendPool.execute(() -> {
                try {
                    if (w.isOpen()) w.sendText(json);
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private void handleServerMessage(String raw) {
        try {
            JSONObject msg = new JSONObject(raw);

            if (msg.has("setupComplete")) {
                setupDone.set(true);
                startAudioPipeline();
                if (cb != null) cb.onState("listening", "Live connected · " + cfg.voice);
                // Gently greet / prevent 120s idle timeout
                sendRaw(buildTextInputJson("[Live session started. Greet the user very briefly in 1 short sentence and stay ready.]"));
                return;
            }

            if (msg.has("goAway")) {
                JSONObject ga = msg.optJSONObject("goAway");
                String left = ga != null ? ga.optString("timeLeft", "") : "";
                if (cb != null) cb.onState("reconnecting", "Server GoAway " + left);
                return;
            }

            if (msg.has("toolCall")) {
                handleToolCall(msg.optJSONObject("toolCall"));
                return;
            }

            JSONObject sc = msg.optJSONObject("serverContent");
            if (sc == null) return;

            if (sc.optBoolean("interrupted", false)) {
                interruptPlayback();
            }

            JSONObject inTr = sc.optJSONObject("inputTranscription");
            if (inTr != null) {
                String txt = inTr.optString("text", "");
                if (!txt.isEmpty() && cb != null) cb.onTranscript("user", txt, false);
            }

            JSONObject outTr = sc.optJSONObject("outputTranscription");
            if (outTr != null) {
                String txt = outTr.optString("text", "");
                if (!txt.isEmpty() && cb != null) cb.onTranscript("ai", txt, false);
            }

            JSONObject turn = sc.optJSONObject("modelTurn");
            if (turn != null) {
                JSONArray parts = turn.optJSONArray("parts");
                if (parts != null) {
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject p = parts.optJSONObject(i);
                        if (p == null) continue;
                        if (p.has("inlineData")) {
                            JSONObject inline = p.getJSONObject("inlineData");
                            String b64 = inline.optString("data", "");
                            if (!b64.isEmpty()) {
                                byte[] pcm = Base64.decode(b64, Base64.DEFAULT);
                                playPcmChunk(pcm);
                            }
                        } else if (p.has("text") && !p.optBoolean("thought", false)) {
                            // Some Live configurations return text parts directly
                            String t = p.optString("text", "");
                            if (!t.isEmpty() && cb != null && outTr == null) {
                                cb.onTranscript("ai", t, false);
                            }
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                aiSpeaking.set(false);
                if (cb != null && active.get() && !paused.get()) {
                    cb.onTranscript("turn_end", "", true);
                    cb.onState(muted.get() ? "muted" : "listening", muted.get() ? "Mic muted" : "Listening");
                }
            }
        } catch (Exception e) {
            // Keep streaming on benign parse hiccups
        }
    }

    private void handleToolCall(final JSONObject toolCall) {
        if (toolCall == null) return;
        JSONArray calls = toolCall.optJSONArray("functionCalls");
        if (calls == null || calls.length() == 0) return;

        Thread t = new Thread(() -> {
            JSONArray responses = new JSONArray();
            for (int i = 0; i < calls.length(); i++) {
                JSONObject fc = calls.optJSONObject(i);
                if (fc == null) continue;
                String id = fc.optString("id", "");
                String name = fc.optString("name", "");
                JSONObject args = fc.optJSONObject("args");
                if (args == null) args = new JSONObject();

                if (cb != null) {
                    cb.onState("tool", "Running " + name + "...");
                    cb.onToolCall(name, args);
                }
                JSONObject resultObj;
                try {
                    resultObj = (cb != null) ? cb.executeTool(name, args) : new JSONObject().put("result", "ok");
                } catch (Exception e) {
                    resultObj = new JSONObject();
                    try { resultObj.put("error", e.getMessage()); } catch (Exception ignored) {}
                }
                try {
                    responses.put(new JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("response", resultObj));
                } catch (Exception ignored) {}
            }
            sendRaw(buildToolResponseJson(responses));
        }, "ultron-live-tool");
        t.setDaemon(true);
        t.start();
    }

    private void startAudioPipeline() {
        try {
            int outMin = AudioTrack.getMinBufferSize(OUTPUT_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            player = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUTPUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(Math.max(outMin * 2, 16384))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
            player.play();
        } catch (Exception e) {
            if (cb != null) cb.onError("Audio output error: " + e.getMessage(), true);
        }

        try {
            int inMin = AudioRecord.getMinBufferSize(INPUT_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                Math.max(inMin * 2, PCM_CHUNK_BYTES * 4)
            );
            int sid = recorder.getAudioSessionId();
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sid);
                if (aec != null) aec.setEnabled(true);
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sid);
                if (ns != null) ns.setEnabled(true);
            }
            recorder.startRecording();
        } catch (Exception e) {
            if (cb != null) cb.onError("Microphone error: " + e.getMessage(), true);
            return;
        }

        micThread = new Thread(this::micLoop, "ultron-live-mic");
        micThread.setDaemon(true);
        micThread.start();
    }

    private void micLoop() {
        byte[] buf = new byte[PCM_CHUNK_BYTES];
        while (active.get() && recorder != null) {
            int n = recorder.read(buf, 0, buf.length);
            if (n <= 0) continue;

            if (muted.get() || paused.get()) {
                emitLevels(0f, aiSpeaking.get() ? 0.25f : 0f);
                continue;
            }

            float rms = computePcm16Rms(buf, n);
            boolean speakingNow = aiSpeaking.get() && (System.currentTimeMillis() - lastAiAudioMs < 700L);
            if (!speakingNow) aiSpeaking.set(false);

            // Client-side barge-in safety gate (if user talks loudly while AI speaks)
            if (cfg.autoBargeIn && speakingNow) {
                if (rms > 0.14f) {
                    bargeFrames++;
                    if (bargeFrames >= 3) {
                        bargeFrames = 0;
                        interruptPlayback();
                    }
                } else {
                    bargeFrames = 0;
                }
            } else {
                bargeFrames = 0;
            }

            emitLevels(Math.min(1f, rms * 3.8f), speakingNow ? 0.45f : 0f);

            byte[] chunk = (n == buf.length) ? buf : java.util.Arrays.copyOf(buf, n);
            sendRaw(buildAudioInputJson(Base64.encodeToString(chunk, Base64.NO_WRAP)));
        }
    }

    private void playPcmChunk(byte[] pcm) {
        if (paused.get() || player == null) return;
        if (!aiSpeaking.getAndSet(true) && cb != null) {
            cb.onState("speaking", "Speaking · " + cfg.voice);
        }
        lastAiAudioMs = System.currentTimeMillis();
        float aiRms = computePcm16Rms(pcm, pcm.length);
        emitLevels(0f, Math.min(1f, aiRms * 3.2f));
        try {
            player.write(pcm, 0, pcm.length);
        } catch (Exception ignored) {}
    }

    private void emitLevels(float mic, float ai) {
        long now = System.currentTimeMillis();
        if (cb != null && now - lastLevelEmitMs >= 80L) {
            lastLevelEmitMs = now;
            cb.onAudioLevel(mic, ai);
        }
    }

    private void teardownAudio() {
        try { if (aec != null) aec.release(); } catch (Exception ignored) {}
        aec = null;
        try { if (ns != null) ns.release(); } catch (Exception ignored) {}
        ns = null;
        try {
            if (recorder != null) {
                recorder.stop();
                recorder.release();
            }
        } catch (Exception ignored) {}
        recorder = null;
        try {
            if (player != null) {
                player.pause();
                player.flush();
                player.release();
            }
        } catch (Exception ignored) {}
        player = null;
        aiSpeaking.set(false);
    }

    // ---- Pure-Java protocol helpers (unit-tested on JVM) ----

    public static String buildSetupJson(String model, String voice, String sysInst,
                                        JSONArray functionDeclarations, boolean googleSearch) throws Exception {
        String cleanModel = (model == null || model.trim().isEmpty()) ? "gemini-live-1" : model.trim();
        if (!cleanModel.startsWith("models/")) cleanModel = "models/" + cleanModel;
        String cleanVoice = (voice == null || voice.trim().isEmpty()) ? "Charon" : voice.trim();

        JSONObject genCfg = new JSONObject()
            .put("responseModalities", new JSONArray().put("AUDIO"))
            .put("speechConfig", new JSONObject().put("voiceConfig",
                new JSONObject().put("prebuiltVoiceConfig",
                    new JSONObject().put("voiceName", cleanVoice))));

        JSONObject setup = new JSONObject()
            .put("model", cleanModel)
            .put("generationConfig", genCfg)
            .put("inputAudioTranscription", new JSONObject())
            .put("outputAudioTranscription", new JSONObject());

        if (sysInst != null && !sysInst.trim().isEmpty()) {
            setup.put("systemInstruction", new JSONObject()
                .put("parts", new JSONArray().put(new JSONObject().put("text", sysInst.trim()))));
        }

        JSONArray tools = new JSONArray();
        if (functionDeclarations != null && functionDeclarations.length() > 0) {
            tools.put(new JSONObject().put("functionDeclarations", functionDeclarations));
        }
        if (googleSearch) {
            tools.put(new JSONObject().put("googleSearch", new JSONObject()));
        }
        if (tools.length() > 0) {
            setup.put("tools", tools);
        }

        return new JSONObject().put("setup", setup).toString();
    }

    public static String buildAudioInputJson(String base64Pcm16k) {
        try {
            return new JSONObject().put("realtimeInput",
                new JSONObject().put("audio",
                    new JSONObject()
                        .put("data", base64Pcm16k)
                        .put("mimeType", "audio/pcm;rate=16000"))).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static String buildVideoInputJson(String base64Jpeg) {
        try {
            return new JSONObject().put("realtimeInput",
                new JSONObject().put("video",
                    new JSONObject()
                        .put("data", base64Jpeg)
                        .put("mimeType", "image/jpeg"))).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static String buildTextInputJson(String text) {
        try {
            return new JSONObject().put("realtimeInput",
                new JSONObject().put("text", text)).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static String buildToolResponseJson(JSONArray functionResponses) {
        try {
            return new JSONObject().put("toolResponse",
                new JSONObject().put("functionResponses", functionResponses)).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static float computePcm16Rms(byte[] pcm, int len) {
        int samples = len / 2;
        if (samples <= 0) return 0f;
        double sumSq = 0.0;
        for (int i = 0; i + 1 < len; i += 2) {
            short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            double v = s / 32768.0;
            sumSq += v * v;
        }
        return (float) Math.sqrt(sumSq / samples);
    }
}
