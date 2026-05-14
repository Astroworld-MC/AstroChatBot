package com.astroworld.chatbot;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

public final class AstroChatBot extends JavaPlugin implements Listener, CommandExecutor {
    private static final String ADMIN_PERMISSION = "astrochatbot.admin";
    private static final PlainTextComponentSerializer PLAIN_TEXT = PlainTextComponentSerializer.plainText();

    private final Object cooldownLock = new Object();
    private final Map<String, Long> categoryCooldowns = new ConcurrentHashMap<>();

    private volatile String botPrefix = "&8[&b&lChat&f&lBot&8] &7";
    private volatile long cooldownMillis = 8_000L;
    private volatile List<Phrase> questionStarters = List.of();
    private volatile List<Phrase> helperPatterns = List.of();
    private volatile Map<String, List<Phrase>> languageMarkers = Map.of();
    private volatile List<Category> categories = List.of();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadRuntimeConfig();
        getLogger().info("Loaded " + this.categories.size() + " chatbot categories.");

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("chatbot") != null) {
            getCommand("chatbot").setExecutor(this);
        } else {
            getLogger().warning("Command /chatbot is missing from plugin.yml");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (player.isOp()) {
            return;
        }

        String rawMessage = PLAIN_TEXT.serialize(event.message());
        if (rawMessage == null || rawMessage.isBlank() || rawMessage.startsWith("/")) {
            return;
        }

        NormalizedMessage normalized = normalizeMessage(rawMessage);
        if (normalized.tokens().size() < 4) {
            return;
        }

        boolean hasIntent = hasIntent(rawMessage, normalized);
        Category category = findMatchingCategory(normalized, hasIntent);
        if (category == null) {
            return;
        }

        String language = detectLanguage(normalized);
        String response = category.responseFor(language);
        if (response == null || response.isBlank()) {
            return;
        }

        if (!tryConsumeCooldown(category.id())) {
            return;
        }

        String consoleLine = "[ChatBot] Matched " + category.id() + " for " + player.getName() + " (lang: " + language + ")";
        Bukkit.getScheduler().runTask(this, () -> {
            Bukkit.broadcastMessage(color(this.botPrefix + response));
            getServer().getLogger().info(consoleLine);
        });
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission(ADMIN_PERMISSION)) {
                sender.sendMessage(color("&cYou do not have permission to reload AstroChatBot."));
                return true;
            }

            reloadConfig();
            loadRuntimeConfig();
            sender.sendMessage(color(this.botPrefix + "Reloaded config.yml."));
            return true;
        }

        sender.sendMessage(color("&cUsage: /chatbot reload"));
        return true;
    }

    private void loadRuntimeConfig() {
        this.botPrefix = getConfig().getString("prefix", "&8[&b&lChat&f&lBot&8] &7");
        this.cooldownMillis = Math.max(0L, getConfig().getLong("cooldown-seconds", 8L)) * 1000L;
        this.questionStarters = compilePhraseList(getConfig().getStringList("intent.question-starters"));
        this.helperPatterns = compilePhraseList(getConfig().getStringList("intent.helper-patterns"));
        this.languageMarkers = loadLanguageMarkers();
        this.categories = loadCategories();

        if (this.categories.isEmpty()) {
            getLogger().warning("No chatbot categories were loaded from config.yml");
        }
    }

    private Map<String, List<Phrase>> loadLanguageMarkers() {
        ConfigurationSection section = getConfig().getConfigurationSection("languages");
        if (section == null) {
            return Map.of();
        }

        Map<String, List<Phrase>> loaded = new LinkedHashMap<>();
        for (String languageCode : section.getKeys(false)) {
            List<Phrase> markers = compilePhraseList(section.getStringList(languageCode + ".markers"));
            loaded.put(languageCode.toLowerCase(Locale.ROOT), markers);
        }
        return Map.copyOf(loaded);
    }

    private List<Category> loadCategories() {
        ConfigurationSection section = getConfig().getConfigurationSection("categories");
        if (section == null) {
            return List.of();
        }

        List<Category> loaded = new ArrayList<>();
        for (String categoryId : section.getKeys(false)) {
            ConfigurationSection categorySection = section.getConfigurationSection(categoryId);
            if (categorySection == null) {
                continue;
            }

            boolean intentRequired = categorySection.getBoolean("intent-required", true);
            List<Phrase> keywords = compilePhraseList(categorySection.getStringList("keywords"));
            Map<String, String> answers = new LinkedHashMap<>();
            ConfigurationSection answersSection = categorySection.getConfigurationSection("answers");
            if (answersSection != null) {
                for (String language : answersSection.getKeys(false)) {
                    String answer = answersSection.getString(language);
                    if (answer != null && !answer.isBlank()) {
                        answers.put(language.toLowerCase(Locale.ROOT), answer);
                    }
                }
            }

            if (keywords.isEmpty() || answers.isEmpty()) {
                getLogger().warning("Skipping category " + categoryId + " because it has no keywords or answers");
                continue;
            }

            loaded.add(new Category(categoryId, intentRequired, List.copyOf(keywords), Map.copyOf(answers)));
        }
        return List.copyOf(loaded);
    }

    private boolean hasIntent(String rawMessage, NormalizedMessage normalized) {
        if (rawMessage.indexOf('?') >= 0) {
            return true;
        }

        for (Phrase starter : this.questionStarters) {
            if (startsWithPhrase(normalized.tokens(), starter.tokens())) {
                return true;
            }
        }

        for (Phrase helper : this.helperPatterns) {
            if (containsPhrase(normalized.tokens(), helper.tokens())) {
                return true;
            }
        }

        return false;
    }

    private Category findMatchingCategory(NormalizedMessage normalized, boolean hasIntent) {
        for (Category category : this.categories) {
            if (category.intentRequired() && !hasIntent) {
                continue;
            }

            for (Phrase keyword : category.keywords()) {
                if (containsPhrase(normalized.tokens(), keyword.tokens())) {
                    return category;
                }
            }
        }
        return null;
    }

    private String detectLanguage(NormalizedMessage normalized) {
        int bestScore = 0;
        String bestLanguage = "en";
        for (Map.Entry<String, List<Phrase>> entry : this.languageMarkers.entrySet()) {
            String language = entry.getKey();
            if ("en".equals(language)) {
                continue;
            }

            int score = 0;
            for (Phrase marker : entry.getValue()) {
                if (containsPhrase(normalized.tokens(), marker.tokens())) {
                    score++;
                }
            }

            if (score > bestScore) {
                bestScore = score;
                bestLanguage = language;
            }
        }
        return bestLanguage;
    }

    private boolean tryConsumeCooldown(String categoryId) {
        long now = System.currentTimeMillis();
        synchronized (this.cooldownLock) {
            Long lastTriggered = this.categoryCooldowns.get(categoryId);
            if (lastTriggered != null && now - lastTriggered < this.cooldownMillis) {
                return false;
            }
            this.categoryCooldowns.put(categoryId, now);
            return true;
        }
    }

    private List<Phrase> compilePhraseList(List<String> inputs) {
        List<Phrase> phrases = new ArrayList<>();
        for (String input : inputs) {
            Phrase phrase = compilePhrase(input);
            if (!phrase.tokens().isEmpty()) {
                phrases.add(phrase);
            }
        }
        return List.copyOf(phrases);
    }

    private Phrase compilePhrase(String input) {
        return new Phrase(splitTokens(normalizeText(input)));
    }

    private NormalizedMessage normalizeMessage(String input) {
        String normalized = normalizeText(input);
        return new NormalizedMessage(normalized, splitTokens(normalized));
    }

    private String normalizeText(String input) {
        String lowered = Normalizer.normalize(input.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "");
        StringBuilder builder = new StringBuilder(lowered.length());
        boolean previousWasSpace = true;
        for (int i = 0; i < lowered.length(); ) {
            int codePoint = lowered.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isLetterOrDigit(codePoint)) {
                builder.appendCodePoint(codePoint);
                previousWasSpace = false;
            } else if (!previousWasSpace) {
                builder.append(' ');
                previousWasSpace = true;
            }
        }

        int length = builder.length();
        if (length > 0 && builder.charAt(length - 1) == ' ') {
            builder.setLength(length - 1);
        }
        return builder.toString();
    }

    private List<String> splitTokens(String normalized) {
        if (normalized == null || normalized.isBlank()) {
            return List.of();
        }
        return List.of(normalized.split(" +"));
    }

    private boolean startsWithPhrase(List<String> source, List<String> phrase) {
        if (phrase.isEmpty() || source.size() < phrase.size()) {
            return false;
        }

        for (int i = 0; i < phrase.size(); i++) {
            if (!source.get(i).equals(phrase.get(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean containsPhrase(List<String> source, List<String> phrase) {
        if (phrase.isEmpty() || source.size() < phrase.size()) {
            return false;
        }

        int limit = source.size() - phrase.size();
        for (int i = 0; i <= limit; i++) {
            boolean matches = true;
            for (int j = 0; j < phrase.size(); j++) {
                if (!source.get(i + j).equals(phrase.get(j))) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return true;
            }
        }
        return false;
    }

    private String color(String input) {
        return ChatColor.translateAlternateColorCodes('&', input);
    }

    private record Phrase(List<String> tokens) {
    }

    private record Category(String id, boolean intentRequired, List<Phrase> keywords, Map<String, String> answers) {
        private String responseFor(String language) {
            return this.answers.getOrDefault(language, this.answers.get("en"));
        }
    }

    private record NormalizedMessage(String normalized, List<String> tokens) {
    }
}
