package com.projectultron.assistant;

import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Random;

/**
 * Multi-Provider AI Image Prompt Enhancer & Image Generator (v6.5.0).
 * Supports:
 *  - Offline prompt enhancer (Midjourney / Flux / Imagen / Ideogram / DALL-E ready)
 *  - Pollinations AI (free, zero API key required)
 *  - Gemini Imagen 3 (uses operator's saved Gemini API key)
 *  - Any OpenAI-compatible Image API (OpenAI DALL-E / gpt-image-1, Together, Fireworks, local SD Forge/Comfy bridge)
 */
public final class AiImageEngine {
    private AiImageEngine() {}

    public static String buildLocalEnhancedPrompt(String idea, String style, String aspect) {
        String base = idea == null ? "" : idea.trim();
        String st = style == null ? "cinematic" : style.trim().toLowerCase(Locale.ROOT);
        String styleDesc;
        if (st.contains("photo")) {
            styleDesc = "ultra-detailed photorealistic photography, 85mm lens, natural skin texture, shallow depth of field, soft golden lighting, crisp focus";
        } else if (st.contains("anime")) {
            styleDesc = "high-craft modern anime key visual, sharp lineart, vibrant atmospheric lighting, expressive composition, Makoto Shinkai inspired sky";
        } else if (st.contains("thumb")) {
            styleDesc = "high-CTR YouTube thumbnail composition, bold rim lighting, dramatic contrast, clear central subject, clean background separation, vivid colors";
        } else if (st.contains("3d")) {
            styleDesc = "stylized 3D octane render, smooth subsurface scattering, volumetric studio lighting, tactile materials, clean depth";
        } else if (st.contains("logo") || st.contains("minimal")) {
            styleDesc = "clean minimalist vector logo mark, balanced geometric symmetry, crisp edges, flat modern palette on solid dark background, no clutter";
        } else if (st.contains("neon") || st.contains("ultron")) {
            styleDesc = "futuristic crimson and obsidian sci-fi aesthetic, glowing neon red edge light, brushed titanium reflections, volumetric fog, dramatic mood";
        } else {
            styleDesc = "cinematic widescreen framing, dramatic volumetric lighting, rich textures, atmospheric depth, masterful color grading, ultra sharp";
        }
        String ratio = (aspect == null || aspect.isEmpty()) ? "1:1" : aspect;
        return base + ", " + styleDesc + ", aspect ratio " + ratio + ", 8k detail"
            + "\n\nNegative Prompt: blurry, low resolution, watermark, text artifacts, distorted hands, extra limbs, oversaturated noise";
    }

    public static int[] dimensionsForAspect(String aspect) {
        if ("9:16".equals(aspect)) return new int[]{576, 1024};
        if ("16:9".equals(aspect)) return new int[]{1024, 576};
        return new int[]{768, 768};
    }

    public static String sizeForOpenAi(String aspect) {
        if ("9:16".equals(aspect)) return "1024x1536";
        if ("16:9".equals(aspect)) return "1536x1024";
        return "1024x1024";
    }

    public static String generatePollinationsDataUrl(String prompt, String aspect) throws Exception {
        int[] wh = dimensionsForAspect(aspect);
        int seed = new Random().nextInt(999999);
        String enc = URLEncoder.encode(prompt.trim(), "UTF-8").replace("+", "%20");
        String urlStr = "https://image.pollinations.ai/prompt/" + enc
            + "?width=" + wh[0] + "&height=" + wh[1] + "&nologo=true&seed=" + seed;
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", "ProjectUltronAndroid/6.5");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(45000);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new RuntimeException("Pollinations HTTP " + code);
        }
        byte[] bytes = readAll(conn.getInputStream());
        conn.disconnect();
        if (bytes.length < 512) throw new RuntimeException("Image provider returned an empty response.");
        String mime = (bytes.length > 3 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P') ? "image/png" : "image/jpeg";
        return "data:" + mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    public static String generateGeminiImagenDataUrl(String apiKey, String prompt, String aspect) throws Exception {
        String urlStr = "https://generativelanguage.googleapis.com/v1beta/models/imagen-3.0-generate-002:predict?key=" + apiKey;
        JSONObject body = new JSONObject()
            .put("instances", new JSONArray().put(new JSONObject().put("prompt", prompt)))
            .put("parameters", new JSONObject().put("sampleCount", 1).put("aspectRatio", (aspect == null || aspect.isEmpty()) ? "1:1" : aspect));
        String respStr = postJson(urlStr, null, body.toString());
        JSONObject resp = new JSONObject(respStr);
        JSONArray preds = resp.optJSONArray("predictions");
        if (preds == null || preds.length() == 0) {
            throw new RuntimeException("Gemini Imagen returned no image (your API tier may not include Imagen 3 — switch provider to Pollinations Free).");
        }
        String b64 = preds.getJSONObject(0).getString("bytesBase64Encoded");
        String mime = preds.getJSONObject(0).optString("mimeType", "image/png");
        return "data:" + mime + ";base64," + b64;
    }

    public static String generateOpenAiCompatDataUrl(String endpointUrl, String apiKey, String model, String prompt, String aspect) throws Exception {
        String urlStr = (endpointUrl == null || endpointUrl.trim().isEmpty())
            ? "https://api.openai.com/v1/images/generations"
            : endpointUrl.trim();
        String mdl = (model == null || model.trim().isEmpty()) ? "dall-e-3" : model.trim();
        JSONObject body = new JSONObject()
            .put("model", mdl)
            .put("prompt", prompt)
            .put("n", 1)
            .put("size", sizeForOpenAi(aspect))
            .put("response_format", "b64_json");
        String respStr = postJson(urlStr, apiKey, body.toString());
        JSONObject resp = new JSONObject(respStr);
        JSONArray data = resp.optJSONArray("data");
        if (data == null || data.length() == 0) {
            throw new RuntimeException("Image API returned empty data array.");
        }
        JSONObject item = data.getJSONObject(0);
        if (item.has("b64_json")) {
            return "data:image/png;base64," + item.getString("b64_json");
        }
        if (item.has("url")) {
            HttpURLConnection conn = (HttpURLConnection) new URL(item.getString("url")).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            byte[] bytes = readAll(conn.getInputStream());
            conn.disconnect();
            return "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
        }
        throw new RuntimeException("Unsupported image API response format.");
    }

    private static String postJson(String urlStr, String bearerKey, String json) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        if (bearerKey != null && !bearerKey.trim().isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerKey.trim());
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (stream != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) sb.append(ln);
            }
        }
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new RuntimeException("Image API HTTP " + code + ": " + SafetyGate.redactSecrets(sb.toString()));
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream is) throws Exception {
        try (InputStream in = is; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }
}
