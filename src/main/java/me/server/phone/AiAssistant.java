package me.server.phone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The phone's AI assistant. Talks to any service that offers an OpenAI-style
 * "chat/completions" web API (Groq, Google Gemini, OpenRouter, Mistral, ...),
 * so the provider is just a few lines in config.yml.
 */
final class AiAssistant {

    private record Result(String text, boolean ok) {}

    private static final String DEFAULT_PROMPT =
            "You are %NAME%, a friendly assistant inside the phone of a Minecraft server. "
            + "Answer in plain text with no markdown and at most three short sentences. "
            + "Help with Minecraft and with this server. Never ask for or repeat personal information, "
            + "passwords or coordinates. If you do not know something, say so.";

    private final PhonePlugin plugin;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<UUID, Long> lastAsk = new HashMap<>();
    private final Map<UUID, Integer> perPlayer = new HashMap<>();
    private final Map<UUID, List<String[]>> history = new HashMap<>();   // {role, text}
    private LocalDate day = LocalDate.now(PhonePlugin.zone());
    private int total;

    AiAssistant(PhonePlugin plugin) { this.plugin = plugin; }

    private FileConfiguration cfg() { return plugin.getConfig(); }

    boolean enabled() {
        return cfg().getBoolean("ai-enabled", false) && !cfg().getString("ai-api-key", "").isBlank();
    }

    String name() { return cfg().getString("ai-name", "Phone Assistant"); }

    void forget(UUID id) { history.remove(id); lastAsk.remove(id); }

    private void rollDay() {
        LocalDate today = LocalDate.now(PhonePlugin.zone());
        if (!today.equals(day)) { day = today; perPlayer.clear(); total = 0; }
    }

    /** Asks the assistant. Runs the request off the main thread and calls done on the main thread. */
    void ask(Player p, String question, Consumer<String> done) {
        if (!enabled()) { done.accept("The assistant isn't set up on this server."); return; }
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) { done.accept("Ask me something first."); return; }
        if (q.length() > 300) q = q.substring(0, 300);

        UUID id = p.getUniqueId();
        rollDay();
        long now = System.currentTimeMillis();
        long cooldown = cfg().getLong("ai-cooldown-seconds", 10) * 1000L;
        Long last = lastAsk.get(id);
        if (last != null && now - last < cooldown) { done.accept("Please wait a few seconds before asking again."); return; }
        if (perPlayer.getOrDefault(id, 0) >= cfg().getInt("ai-daily-limit-per-player", 20)) {
            done.accept("You've used all your questions for today."); return;
        }
        if (total >= cfg().getInt("ai-daily-limit-total", 800)) {
            done.accept("The assistant is resting for today. Try again tomorrow."); return;
        }
        lastAsk.put(id, now);
        perPlayer.merge(id, 1, Integer::sum);
        total++;

        final String asked = q;
        final String url = cfg().getString("ai-base-url", "https://api.groq.com/openai/v1").replaceAll("/+$", "")
                + "/chat/completions";
        final String key = cfg().getString("ai-api-key", "").trim();
        final String body = buildBody(id, asked).toString();

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Result result;
            try {
                result = send(url, key, body);
            } catch (Exception ex) {
                plugin.getLogger().warning("AI request failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                result = new Result("The assistant is unavailable right now.", false);
            }
            final Result r = result;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (r.ok()) remember(id, asked, r.text());
                done.accept(r.text());
            });
        });
    }

    private String systemPrompt() {
        String prompt = cfg().getString("ai-system-prompt", "");
        if (prompt == null || prompt.isBlank()) prompt = DEFAULT_PROMPT;
        prompt = prompt.replace("%NAME%", name());
        String info = cfg().getString("ai-server-info", "");
        if (info != null && !info.isBlank()) prompt += "\n\nInformation about this server:\n" + info.trim();
        return prompt;
    }

    private static JsonObject msg(String role, String text) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", text);
        return o;
    }

    private JsonObject buildBody(UUID id, String question) {
        JsonObject o = new JsonObject();
        o.addProperty("model", cfg().getString("ai-model", "openai/gpt-oss-120b"));
        o.addProperty("max_tokens", cfg().getInt("ai-max-tokens", 400));
        o.addProperty("temperature", 0.7);
        JsonArray messages = new JsonArray();
        messages.add(msg("system", systemPrompt()));
        for (String[] h : history.getOrDefault(id, List.of())) messages.add(msg(h[0], h[1]));
        messages.add(msg("user", question));
        o.add("messages", messages);
        return o;
    }

    private void remember(UUID id, String question, String answer) {
        List<String[]> h = history.computeIfAbsent(id, k -> new ArrayList<>());
        h.add(new String[] {"user", question});
        h.add(new String[] {"assistant", answer});
        while (h.size() > 6) h.remove(0);
    }

    private Result send(String url, String key, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        int code = res.statusCode();
        if (code == 429) return new Result("The assistant is busy. Try again in a minute.", false);
        if (code / 100 != 2) {
            String snippet = res.body() == null ? "" : res.body();
            if (snippet.length() > 300) snippet = snippet.substring(0, 300);
            plugin.getLogger().warning("AI service answered HTTP " + code + ": " + snippet);
            return new Result("The assistant is unavailable right now.", false);
        }
        JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
        JsonArray choices = json.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) return new Result("The assistant had no answer.", false);
        JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        JsonElement content = message == null ? null : message.get("content");
        if (content == null || content.isJsonNull()) return new Result("The assistant had no answer.", false);
        String text = clean(content.getAsString());
        if (text.isEmpty()) return new Result("The assistant had no answer.", false);
        return new Result(text, true);
    }

    /** Removes markdown, colour codes and hidden "thinking" so the answer reads cleanly in game. */
    private String clean(String raw) {
        String s = raw.replaceAll("(?s)<think>.*?</think>", "")
                .replace("§", "")
                .replaceAll("[*_`#]+", "")
                .trim();
        int max = Math.max(100, cfg().getInt("ai-max-answer-chars", 500));
        if (s.length() > max) s = s.substring(0, max).trim() + "...";
        return s;
    }
}
