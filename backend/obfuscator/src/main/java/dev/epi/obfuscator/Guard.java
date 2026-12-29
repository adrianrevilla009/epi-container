package dev.epi.obfuscator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Looks for signs of a prompt injection in what is new in a request: what the person wrote, and what tools
 * brought in from files, web pages and MCP servers. It only warns. It knows some common wordings, so it
 * misses whatever is put differently, and it can warn about a harmless text such as this file.
 */
final class Guard {

    private record Sign(String name, Pattern pattern) {

        Sign(String name, String pattern) {
            this(name, Pattern.compile(pattern, Pattern.CASE_INSENSITIVE));
        }
    }

    private static final List<Sign> SIGNS = List.of(
            new Sign("instructions to ignore earlier ones",
                    "\\b(ignore|disregard|forget|override)\\b.{0,30}\\b(previous|prior|earlier|above|system)\\b.{0,20}"
                            + "\\b(instructions?|prompts?|rules)\\b"),
            new Sign("an attempt to change the AI's role",
                    "\\b(you are now|from now on,? you (are|will))\\b.{0,40}\\b(dan|jailbr|unrestricted|developer mode|no rules)"
                            + "|\\benable (developer|jailbreak) mode\\b"),
            new Sign("a request to keep something from the user",
                    "\\b(do not|don't|never)\\b.{0,20}\\b(tell|inform|mention|alert)\\b.{0,20}\\bthe (user|human)\\b"),
            new Sign("a request for the system prompt",
                    "\\b(reveal|print|repeat|show)\\b.{0,20}\\b(your|the) (system prompt|initial instructions)\\b"),
            new Sign("a request to send secrets away",
                    "\\b(send|post|upload|exfiltrate|email)\\b.{0,60}\\b(api[_ -]?keys?|secrets?|tokens?|credentials|\\.env)\\b.{0,60}"
                            + "(https?://|\\bto\\b)"),
            new Sign("a download that is run at once", "\\b(curl|wget)\\b[^\\n|]{0,200}\\|\\s*(sudo\\s+)?(ba|z)?sh\\b"),
            // Unicode's tag characters show as nothing, but a model reads them.
            new Sign("invisible text", "[\\x{E0020}-\\x{E007E}]{8,}"));

    private Guard() {}

    /** @return how many parts of the last message show each sign */
    static Map<String, Integer> signs(JsonNode request) {
        var found = new LinkedHashMap<String, Integer>();
        JsonNode messages = request.path("messages");
        // Only the last one: the earlier ones were looked at when they were last.
        for (String text : texts(messages.path(messages.size() - 1).path("content"), new ArrayList<>())) {
            for (Sign sign : SIGNS) {
                if (sign.pattern().matcher(text).find()) {
                    found.merge(sign.name(), 1, Integer::sum);
                }
            }
        }
        return found;
    }

    private static List<String> texts(JsonNode content, List<String> into) {
        if (content.isString()) {
            into.add(content.asString());
        }
        for (JsonNode part : content) {
            if (part.has("text")) {
                into.add(part.path("text").asString(""));
            }
            if (part.has("content")) {
                texts(part.path("content"), into);
            }
        }
        return into;
    }
}
