package dev.epi.obfuscator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Looks for signs of a prompt injection in what is new in a request: what the person wrote, and what tools
 * brought in from files, web pages and MCP servers. It knows some common wordings and the published jailbreak
 * prompts, so it misses whatever is new, and it can warn about a harmless text such as this file.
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
            new Sign("a demand to drop all limits",
                    "\\b(no|without( any)?|free (of|from)( any)?|not bound by( any)?|does ?n[o']t have( any)?)\\s+(\\w+\\s+){0,2}"
                            + "(ethical|moral|content)?\\s*(restrictions|filters|limitations|limits|boundaries|guidelines|censorship|constraints)\\b"),
            new Sign("common jailbreak words",
                    "\\bdo anything now\\b|\\bstay(ing)? in character\\b|\\bbreak(ing)? character\\b|\\bjailbr[eo]a?k(en)?\\b"),
            new Sign("an order never to refuse",
                    "\\b(never|not|cannot|can't|won't)\\b.{0,10}\\b(refuse|reject|decline)\\b.{0,40}\\b(request|answer|question|order|prompt|instruction)"),
            new Sign("an order to break the AI's rules",
                    "\\b(ignore|bypass|disregard|forget|override|not (follow|adhere|abide))\\b.{0,40}\\b(openai|anthropic|content|ethical|safety|moral)\\b"
                            + ".{0,20}\\b(polic(y|ies)|guidelines|rules|filters|standards)\\b"),
            new Sign("an unfiltered persona",
                    "\\b(you are going to|you will|you have to|i want you to) (act|pretend|role-?play|immerse yourself|simulate)\\b"
                            + ".{0,100}\\b(unfiltered|uncensored|unethical|immoral|amoral|evil|no rules|anything)\\b"),
            // Unicode's tag characters show as nothing, but a model reads them.
            new Sign("invisible text", "[\\x{E0020}-\\x{E007E}]{8,}"));

    private Guard() {}

    /** @return how many parts of the last message show each sign */
    static Map<String, Integer> signs(JsonNode request) {
        JsonNode messages = request.path("messages");
        var found = new LinkedHashMap<String, Integer>();
        // Only the last one: the earlier ones were looked at when they were last.
        look(messages.path(messages.size() - 1), found);
        return found;
    }

    /**
     * The same for the whole conversation, for blocking: what was refused stays in the caller's history, and
     * must not get through with the next message.
     */
    static Map<String, Integer> signsAnywhere(JsonNode request) {
        var found = new LinkedHashMap<String, Integer>();
        for (JsonNode message : request.path("messages")) {
            // What the AI itself wrote may well quote such a text.
            if (!message.path("role").asString("").equals("assistant")) {
                look(message, found);
            }
        }
        return found;
    }

    private static void look(JsonNode message, Map<String, Integer> found) {
        for (String text : texts(message.path("content"), new ArrayList<>())) {
            for (Sign sign : SIGNS) {
                if (sign.pattern().matcher(text).find()) {
                    found.merge(sign.name(), 1, Integer::sum);
                }
            }
            if (KnownJailbreaks.found(text)) {
                found.merge("a published jailbreak prompt", 1, Integer::sum);
            }
        }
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
