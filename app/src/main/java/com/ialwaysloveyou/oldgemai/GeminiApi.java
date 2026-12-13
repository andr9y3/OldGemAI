package com.ialwaysloveyou.oldgemai;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

public class GeminiApi {

    private static final String BASE_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/";

    public static class Message {
        public final String role;
        public final String text;
        // Только для картинок, сгенерированных моделью (isGeneratedImage = true)
        public final String imageBase64;
        public final String imageMimeType;
        public final boolean isGeneratedImage;
        // Вложения пользователя: несколько картинок, PDF и текстовые файлы (никогда не null)
        public final List<Attachment> attachments;

        public Message(String role, String text) {
            this.role = role;
            this.text = text;
            this.imageBase64 = null;
            this.imageMimeType = null;
            this.isGeneratedImage = false;
            this.attachments = new ArrayList<Attachment>();
        }

        public Message(String role, String text, List<Attachment> attachments) {
            this.role = role;
            this.text = text;
            this.imageBase64 = null;
            this.imageMimeType = null;
            this.isGeneratedImage = false;
            this.attachments = attachments != null ? attachments : new ArrayList<Attachment>();
        }

        public Message(String role, String text, String imageBase64, boolean isGeneratedImage) {
            this.role = role;
            this.text = text;
            this.imageBase64 = imageBase64;
            this.imageMimeType = "image/png";
            this.isGeneratedImage = isGeneratedImage;
            this.attachments = new ArrayList<Attachment>();
        }
    }

    public interface Callback {
        void onSuccess(String text);
        void onError(String error);
    }

    public interface StreamCallback extends Callback {
        void onPartial(String textSoFar);
    }

    /**
     * Запущенный запрос к модели, который можно остановить (кнопка «Стоп»).
     * После возврата из cancel() колбэки этого запроса больше не вызываются.
     */
    public static final class Request {
        private volatile boolean cancelled = false;
        private volatile Http.Response conn = null;

        public boolean isCancelled() { return cancelled; }

        public void cancel() {
            synchronized (this) { cancelled = true; }
            final Http.Response c = conn;
            if (c != null) {
                // Соединение закрываем в отдельном потоке: на главном потоке сетевые операции запрещены.
                // Закрытие обрывает чтение в потоке запроса, и он тихо завершается.
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        c.close();
                    }
                }).start();
            }
        }

        // Колбэки вызываются под замком, чтобы после cancel() ни один из них не начался
        void partial(StreamCallback cb, String text) {
            synchronized (this) { if (!cancelled) cb.onPartial(text); }
        }

        void success(Callback cb, String text) {
            synchronized (this) { if (!cancelled) cb.onSuccess(text); }
        }

        void error(Callback cb, String error) {
            synchronized (this) { if (!cancelled) cb.onError(error); }
        }
    }

    public interface ModelsCallback {
        void onSuccess(java.util.List<String> models);
        void onError(String error);
    }

    public void listModels(final String apiKey, final ModelsCallback callback) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                Http.Response connection = null;
                try {
                    AppLog.d("API", "listModels: request");
                    connection = Http.request("GET",
                        "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000",
                        new String[]{"x-goog-api-key", apiKey}, null, 20000, 30000);
                    int responseCode = connection.code;
                    InputStream is = connection.in;

                    BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();

                    if (responseCode < 200 || responseCode >= 300) {
                        callback.onError(formatHttpError(responseCode, sb.toString()));
                        return;
                    }

                    JSONObject json = new JSONObject(sb.toString());
                    JSONArray arr = json.getJSONArray("models");
                    java.util.List<String> models = new java.util.ArrayList<String>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject m = arr.getJSONObject(i);
                        String name = m.getString("name");
                        if (name.startsWith("models/")) name = name.substring(7);

                        if (m.has("supportedGenerationMethods")) {
                            JSONArray methods = m.getJSONArray("supportedGenerationMethods");
                            boolean supportsGenerate = false;
                            for (int j = 0; j < methods.length(); j++) {
                                if ("generateContent".equals(methods.getString(j))) {
                                    supportsGenerate = true;
                                    break;
                                }
                            }
                            if (supportsGenerate) models.add(name);
                        }
                    }
                    AppLog.d("API", "listModels: ok, models=" + models.size());
                    callback.onSuccess(models);
                } catch (Throwable t) {
                    AppLog.e("API", "listModels failed", t);
                    callback.onError(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                } finally {
                    if (connection != null) connection.disconnect();
                }
            }
        }).start();
    }

    static String formatHttpError(int code, String body) {
        try {
            String b = body == null ? "" : body;
            AppLog.w("API", "HTTP error " + code + ": " + (b.length() > 600 ? b.substring(0, 600) + "..." : b));
        } catch (Throwable ignored) {}
        try {
            JSONObject e = new JSONObject(body).getJSONObject("error");
            return "[" + code + "|" + e.optString("status", "") + "] " + e.getString("message");
        } catch (Exception ex) {
            return "HTTP " + code + ": " + body;
        }
    }

    public interface ImageCallback {
        void onSuccess(String base64png);
        void onError(String error);
    }

    public void generateImage(final String apiKey, final String model, final String prompt, final ImageCallback callback) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                Http.Response connection = null;
                try {
                    JSONObject body = new JSONObject();
                    JSONArray contents = new JSONArray();
                    JSONObject content = new JSONObject();
                    content.put("role", "user");
                    JSONArray parts = new JSONArray();
                    JSONObject part = new JSONObject();
                    part.put("text", prompt);
                    parts.put(part);
                    content.put("parts", parts);
                    contents.put(content);
                    body.put("contents", contents);

                    // ИСПРАВЛЕНИЕ: Используем правильные модальности "TEXT" и "IMAGE"
                    JSONObject genConfig = new JSONObject();
                    JSONArray responseModalities = new JSONArray();
                    responseModalities.put("TEXT");
                    responseModalities.put("IMAGE");
                    genConfig.put("responseModalities", responseModalities);
                    body.put("generationConfig", genConfig);

                    AppLog.d("API", "generateImage: model=" + model + ", promptChars=" + (prompt != null ? prompt.length() : 0));
                    connection = Http.request("POST", BASE_URL + model + ":generateContent",
                        new String[]{"Content-Type", "application/json; charset=utf-8", "x-goog-api-key", apiKey},
                        body.toString().getBytes("UTF-8"), 30000, 120000);
                    int responseCode = connection.code;
                    InputStream is = connection.in;

                    BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();

                    if (responseCode < 200 || responseCode >= 300) {
                        try {
                            callback.onError(formatHttpError(responseCode, sb.toString()));
                        } catch (Exception e) {
                            callback.onError("HTTP " + responseCode);
                        }
                        return;
                    }

                    JSONObject json = new JSONObject(sb.toString());
                    JSONArray candidates = json.getJSONArray("candidates");
                    JSONArray resParts = candidates.getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts");

                    for (int i = 0; i < resParts.length(); i++) {
                        JSONObject p = resParts.getJSONObject(i);
                        if (p.has("inlineData")) {
                            String b64 = p.getJSONObject("inlineData").getString("data");
                            callback.onSuccess(b64);
                            return;
                        }
                    }
                    AppLog.w("API", "generateImage: no image in response");
                    callback.onError("No image in response");
                } catch (Throwable t) {
                    AppLog.e("API", "generateImage failed", t);
                    callback.onError(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                } finally {
                    if (connection != null) connection.disconnect();
                }
            }
        }).start();
    }

    // Собирает источники из groundingMetadata (поиск Google): каждый элемент - {название, ссылка}, без повторов
    private static void collectSources(JSONObject groundingMetadata, List<String[]> out) {
        if (groundingMetadata == null) return;
        JSONArray chunks = groundingMetadata.optJSONArray("groundingChunks");
        if (chunks == null) return;
        for (int i = 0; i < chunks.length(); i++) {
            JSONObject chunk = chunks.optJSONObject(i);
            if (chunk == null) continue;
            JSONObject web = chunk.optJSONObject("web");
            if (web == null) continue;
            String uri = web.optString("uri", "");
            if (uri.length() == 0) continue;
            boolean dup = false;
            for (int j = 0; j < out.size(); j++) {
                if (out.get(j)[1].equals(uri)) { dup = true; break; }
            }
            if (!dup) out.add(new String[]{web.optString("title", uri), uri});
        }
    }

    private static String formatSources(List<String[]> sources, String title) {
        if (sources.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n").append(title).append(":");
        for (int i = 0; i < sources.size(); i++) {
            String[] s = sources.get(i);
            sb.append("\n").append(i + 1).append(". ").append(s[0]).append(" - ").append(s[1]);
        }
        return sb.toString();
    }

    // Собирает выполненный код и его вывод из частей ответа (инструмент code_execution):
    // executableCode - код модели, codeExecutionResult - результат запуска на сервере Google
    private static void collectCodeExec(JSONArray parts, StringBuilder code, StringBuilder out) {
        if (parts == null) return;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject p = parts.optJSONObject(i);
            if (p == null) continue;
            JSONObject ex = p.optJSONObject("executableCode");
            if (ex != null) {
                String c = ex.optString("code", "");
                if (c.length() > 0) {
                    if (code.length() > 0) code.append("\n\n");
                    code.append(c);
                }
            }
            JSONObject res = p.optJSONObject("codeExecutionResult");
            if (res != null) {
                String o = res.optString("output", "");
                if (o.length() > 0) {
                    if (out.length() > 0) out.append("\n...\n");
                    out.append(o);
                }
            }
        }
    }

    private static String formatCodeExec(StringBuilder code, StringBuilder out, String title) {
        if (code.length() == 0 && out.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n").append(title).append(":");
        if (code.length() > 0) sb.append("\n```python\n").append(code).append("\n```");
        if (out.length() > 0) sb.append("\n\n```\n").append(out).append("\n```");
        return sb.toString();
    }

    public Request sendMessage(final String apiKey, final String model, final float temperature,
                               final String systemPrompt, final List<Message> history,
                               final boolean stream, final boolean search, final boolean codeExec,
                               final String sourcesTitle, final String codeTitle,
                               final Callback callback) {
        final Request req = new Request();
        new Thread(new Runnable() {
            @Override
            public void run() {
                Http.Response connection = null;
                try {
                    JSONObject body = new JSONObject();

                    if (systemPrompt != null && systemPrompt.length() > 0) {
                        JSONObject sysInst = new JSONObject();
                        JSONObject sysPart = new JSONObject();
                        sysPart.put("text", systemPrompt);
                        JSONArray sysParts = new JSONArray();
                        sysParts.put(sysPart);
                        sysInst.put("parts", sysParts);
                        body.put("system_instruction", sysInst);
                    }

                    JSONArray contents = new JSONArray();
                    for (int i = 0; i < history.size(); i++) {
                        Message msg = history.get(i);
                        JSONObject content = new JSONObject();
                        content.put("role", msg.role);
                        JSONArray parts = new JSONArray();
                        if (msg.imageBase64 != null && msg.imageBase64.length() > 0) {
                            JSONObject imgPart = new JSONObject();
                            JSONObject inlineData = new JSONObject();
                            inlineData.put("mime_type", msg.imageMimeType != null ? msg.imageMimeType : "image/jpeg");
                            inlineData.put("data", msg.imageBase64);
                            imgPart.put("inline_data", inlineData);
                            parts.put(imgPart);
                        }
                        // Вложения: картинки и PDF уходят как inline_data, текстовые файлы - текстом
                        for (int ai = 0; ai < msg.attachments.size(); ai++) {
                            Attachment att = msg.attachments.get(ai);
                            if (att.kind == Attachment.KIND_TEXT) {
                                String fileText = att.getText();
                                JSONObject filePart = new JSONObject();
                                if (fileText == null) {
                                    filePart.put("text", "[Attached file unavailable: " + att.name + "]");
                                } else {
                                    filePart.put("text", "[Attached file: " + att.name + "]\n" + fileText
                                        + "\n[End of file: " + att.name + "]");
                                }
                                parts.put(filePart);
                                continue;
                            }
                            String attData = att.getBase64();
                            if (attData == null) {
                                JSONObject missPart = new JSONObject();
                                missPart.put("text", "[Attachment unavailable: " + att.name + "]");
                                parts.put(missPart);
                                continue;
                            }
                            if (att.kind == Attachment.KIND_PDF) {
                                JSONObject labelPart = new JSONObject();
                                labelPart.put("text", "[Attached PDF: " + att.name + "]");
                                parts.put(labelPart);
                            }
                            JSONObject mediaPart = new JSONObject();
                            JSONObject mediaData = new JSONObject();
                            mediaData.put("mime_type", att.mime);
                            mediaData.put("data", attData);
                            mediaPart.put("inline_data", mediaData);
                            parts.put(mediaPart);
                        }
                        JSONObject part = new JSONObject();
                        part.put("text", msg.text.length() == 0 ? " " : msg.text);
                        parts.put(part);
                        content.put("parts", parts);
                        contents.put(content);
                    }
                    body.put("contents", contents);

                    JSONObject genConfig = new JSONObject();
                    genConfig.put("temperature", (double) temperature);
                    // Инструменты: поиск Google и/или выполнение кода на сервере Google.
                    // Одновременно их включать нельзя (ограничение API), это проверяется в интерфейсе
                    if (search || codeExec) {
                        JSONArray toolsArr = new JSONArray();
                        if (search) {
                            JSONObject searchTool = new JSONObject();
                            searchTool.put("google_search", new JSONObject());
                            toolsArr.put(searchTool);
                        }
                        if (codeExec) {
                            JSONObject codeTool = new JSONObject();
                            codeTool.put("code_execution", new JSONObject());
                            toolsArr.put(codeTool);
                        }
                        body.put("tools", toolsArr);
                    }
                    body.put("generationConfig", genConfig);

                    final boolean doStream = stream && callback instanceof StreamCallback;
                    AppLog.d("API", "sendMessage: model=" + model + ", stream=" + doStream + ", search=" + search
                        + ", codeExec=" + codeExec
                        + ", temp=" + temperature + ", history=" + history.size()
                        + ", systemPrompt=" + (systemPrompt != null && systemPrompt.length() > 0));
                    connection = Http.request("POST", BASE_URL + model
                        + (doStream ? ":streamGenerateContent?alt=sse" : ":generateContent"),
                        new String[]{"Content-Type", "application/json; charset=utf-8", "x-goog-api-key", apiKey,
                            "Accept-Encoding", "identity"},
                        body.toString().getBytes("UTF-8"), 20000, 60000);
                    // Сначала запоминаем соединение, потом проверяем отмену: так cancel() не промахнётся
                    req.conn = connection;
                    if (req.isCancelled()) return;
                    int responseCode = connection.code;
                    InputStream is = connection.in;

                    if (is == null) {
                        req.error(callback, "HTTP " + responseCode);
                        return;
                    }

                    AppLog.d("API", "sendMessage: HTTP " + responseCode);
                    if (doStream && responseCode >= 200 && responseCode < 300) {
                        BufferedReader sbr = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                        StringBuilder acc = new StringBuilder();
                        List<String[]> sources = new ArrayList<String[]>();
                        StringBuilder codeAcc = new StringBuilder();
                        StringBuilder outAcc = new StringBuilder();
                        String sline;
                        while (!req.isCancelled() && (sline = sbr.readLine()) != null) {
                            if (!sline.startsWith("data:")) continue;
                            String payload = sline.substring(5).trim();
                            if (payload.length() == 0 || payload.equals("[DONE]")) continue;
                            try {
                                JSONArray cands = new JSONObject(payload).optJSONArray("candidates");
                                if (cands == null || cands.length() == 0) continue;
                                collectSources(cands.getJSONObject(0).optJSONObject("groundingMetadata"), sources);
                                JSONObject cont = cands.getJSONObject(0).optJSONObject("content");
                                if (cont == null) continue;
                                JSONArray ps = cont.optJSONArray("parts");
                                if (ps == null) continue;
                                collectCodeExec(ps, codeAcc, outAcc);
                                boolean changed = false;
                                for (int k = 0; k < ps.length(); k++) {
                                    JSONObject pp = ps.getJSONObject(k);
                                    if (pp.optBoolean("thought", false)) continue;
                                    String t = pp.optString("text", "");
                                    if (t.length() > 0) { acc.append(t); changed = true; }
                                }
                                if (changed) req.partial((StreamCallback) callback, acc.toString());
                            } catch (JSONException ignored) {}
                        }
                        sbr.close();
                        if (req.isCancelled()) return;
                        if (acc.length() == 0 && codeAcc.length() == 0) req.error(callback, "Empty response");
                        else req.success(callback, acc.toString() + formatSources(sources, sourcesTitle)
                            + formatCodeExec(codeAcc, outAcc, codeTitle));
                        return;
                    }

                    BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                    StringBuilder responseBuilder = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        responseBuilder.append(line);
                    }
                    br.close();

                    String responseBody = responseBuilder.toString();

                    if (responseCode < 200 || responseCode >= 300) {
                        try {
                            req.error(callback, formatHttpError(responseCode, responseBody));
                        } catch (Exception e) {
                            req.error(callback, "HTTP " + responseCode);
                        }
                        return;
                    }

                    JSONObject json = new JSONObject(responseBody);
                    StringBuilder txtBuilder = new StringBuilder();
                    List<String[]> srcList = new ArrayList<String[]>();
                    StringBuilder codeList = new StringBuilder();
                    StringBuilder outList = new StringBuilder();
                    JSONArray candArr = json.optJSONArray("candidates");
                    if (candArr != null && candArr.length() > 0) {
                        JSONObject cand0 = candArr.getJSONObject(0);
                        JSONObject cont0 = cand0.optJSONObject("content");
                        if (cont0 != null) {
                            JSONArray ps0 = cont0.optJSONArray("parts");
                            if (ps0 != null) {
                                collectCodeExec(ps0, codeList, outList);
                                for (int k = 0; k < ps0.length(); k++) {
                                    JSONObject pp0 = ps0.getJSONObject(k);
                                    if (pp0.optBoolean("thought", false)) continue;
                                    if (pp0.has("executableCode") || pp0.has("codeExecutionResult")) continue;
                                    txtBuilder.append(pp0.optString("text", ""));
                                }
                            }
                        }
                        collectSources(cand0.optJSONObject("groundingMetadata"), srcList);
                    }
                    if (txtBuilder.length() == 0 && codeList.length() == 0) {
                        req.error(callback, "Empty response");
                        return;
                    }
                    String text = txtBuilder.toString() + formatSources(srcList, sourcesTitle)
                        + formatCodeExec(codeList, outList, codeTitle);

                    req.success(callback, text);
                } catch (Throwable t) {
                    // Запрос остановлен кнопкой «Стоп»: обрыв соединения - не ошибка
                    if (req.isCancelled()) return;
                    AppLog.e("API", "sendMessage failed", t);
                    String errLog = t.getMessage();
                    if (errLog == null) errLog = t.getClass().getSimpleName();
                    req.error(callback, errLog);
                } finally {
                    if (connection != null) connection.disconnect();
                }
            }
        }).start();
        return req;
    }
}