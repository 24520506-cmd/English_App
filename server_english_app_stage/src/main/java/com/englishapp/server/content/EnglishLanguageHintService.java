package com.englishapp.server.content;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class EnglishLanguageHintService {
    public static final String DICTIONARY_VERSION = "common-en-v1";
    private static final double WARNING_THRESHOLD = 0.60;
    private static final String WARNING_MESSAGE = "Câu có vẻ chưa phải tiếng Anh, bạn muốn sửa không?";
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z]+");
    private final Set<String> words = loadDictionary();

    public Map<String, Object> warning(String sentence, JsonNode vocabulary) {
        Set<String> lessonWords = lessonWords(vocabulary);
        Matcher matcher = TOKEN.matcher(sentence == null ? "" : sentence);
        int total = 0, recognized = 0;
        while (matcher.find()) {
            total++;
            String token = matcher.group().toLowerCase(Locale.ROOT);
            if (recognized(token, lessonWords)) recognized++;
        }
        double percent = total == 0 ? 0 : Math.round(recognized * 1000.0 / total) / 10.0;
        boolean show = total > 0 && recognized / (double) total < WARNING_THRESHOLD;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("show_warning", show);
        result.put("message", show ? WARNING_MESSAGE : "");
        result.put("recognized_tokens", recognized);
        result.put("total_tokens", total);
        result.put("recognized_percent", percent);
        result.put("threshold_percent", 60);
        result.put("dictionary_version", DICTIONARY_VERSION);
        return result;
    }

    private boolean recognized(String token, Set<String> lessonWords) {
        if (lessonWords.contains(token) || words.contains(token)) return true;
        for (String candidate : roots(token)) if (lessonWords.contains(candidate) || words.contains(candidate)) return true;
        return false;
    }

    private static Set<String> lessonWords(JsonNode vocabulary) {
        Set<String> result = new HashSet<>();
        if (!vocabulary.isArray()) return result;
        for (JsonNode item : vocabulary) {
            addTokens(result, item.path("headword").asString(""));
            JsonNode forms = item.path("accepted_forms");
            if (forms.isArray()) for (JsonNode form : forms) if (form.isTextual()) addTokens(result, form.asString());
        }
        return result;
    }

    private static void addTokens(Set<String> target, String value) {
        Matcher matcher = TOKEN.matcher(value);
        while (matcher.find()) target.add(matcher.group().toLowerCase(Locale.ROOT));
    }

    private static Set<String> roots(String token) {
        Set<String> roots = new HashSet<>();
        if (token.length() > 4 && token.endsWith("ied")) roots.add(token.substring(0, token.length() - 3) + "y");
        int size = token.length();
        if (size > 4 && token.endsWith("ies")) roots.add(token.substring(0, size - 3) + "y");
        if (size > 4 && token.endsWith("es")) roots.add(token.substring(0, size - 2));
        if (size > 3 && token.endsWith("s")) roots.add(token.substring(0, size - 1));
        if (size > 5 && token.endsWith("ing")) {
            String stem = token.substring(0, size - 3); roots.add(stem); roots.add(stem + "e");
            if (stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2))
                roots.add(stem.substring(0, stem.length() - 1));
        }
        if (size > 4 && token.endsWith("ed")) {
            String stem = token.substring(0, size - 2); roots.add(stem); roots.add(stem + "e");
            if (stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2))
                roots.add(stem.substring(0, stem.length() - 1));
        }
        if (size > 4 && token.endsWith("ly")) roots.add(token.substring(0, size - 2));
        if (size > 4 && token.endsWith("er")) { roots.add(token.substring(0, size - 2)); roots.add(token.substring(0, size - 1)); }
        if (size > 5 && token.endsWith("est")) { roots.add(token.substring(0, size - 3)); roots.add(token.substring(0, size - 2)); }
        return roots;
    }

    private static Set<String> loadDictionary() {
        InputStream stream = EnglishLanguageHintService.class.getResourceAsStream("/dictionary/common-en-v1.txt");
        if (stream == null) throw new IllegalStateException("Missing versioned English hint dictionary " + DICTIONARY_VERSION);
        Set<String> result = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                String content = line.split("#", 2)[0].toLowerCase(Locale.ROOT);
                for (String word : content.split("\\s+")) if (word.matches("[a-z]+")) result.add(word);
            }
        } catch (Exception error) {
            throw new IllegalStateException("Could not read English hint dictionary " + DICTIONARY_VERSION, error);
        }
        if (result.isEmpty()) throw new IllegalStateException("English hint dictionary " + DICTIONARY_VERSION + " is empty");
        return Set.copyOf(result);
    }
}
