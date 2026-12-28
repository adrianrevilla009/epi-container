package dev.epi.obfuscator;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Hides values in one AI request, and restores them in its answer.
 *
 * <p>A placeholder is computed from the value and the run, so the same value gets the same placeholder
 * in every request of a run, and nothing has to be remembered: a client sends the whole conversation
 * each time, so the values behind the placeholders in an answer are always in its request.
 */
final class Placeholders {

    static final String SHAPE = "EPI_[A-Z]{1,8}_[0-9a-f]{12}";
    private static final Pattern PLACEHOLDER = Pattern.compile(SHAPE);
    /** The end of a text that could still grow into a placeholder. */
    private static final Pattern UNFINISHED =
            Pattern.compile("(?:E|EP|EPI|EPI_[A-Z]{0,8}|EPI_[A-Z]{1,8}_[0-9a-f]{0,11})$");

    private final Detector detector;
    private final Mac mac;
    private final Map<String, String> values = new HashMap<>();
    private final Map<Detector.Kind, Integer> counts = new EnumMap<>(Detector.Kind.class);

    /** @param key random, so that nobody can check guesses against a placeholder */
    Placeholders(Detector detector, byte[] key, String run) {
        this.detector = detector;
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] runKey = mac.doFinal(run.getBytes(StandardCharsets.UTF_8));
            mac.init(new SecretKeySpec(runKey, "HmacSHA256"));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String hide(String text) {
        var hidden = new StringBuilder();
        int from = 0;
        for (Detector.Finding finding : detector.find(text)) {
            String value = text.substring(finding.start(), finding.end());
            hidden.append(text, from, finding.start()).append(placeholder(finding.kind(), value));
            from = finding.end();
        }
        return from == 0 ? text : hidden.append(text, from, text.length()).toString();
    }

    private String placeholder(Detector.Kind kind, String value) {
        byte[] hash = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        String placeholder = "EPI_" + kind + "_" + HexFormat.of().formatHex(hash, 0, 6);
        if (values.put(placeholder, value) == null) {
            counts.merge(kind, 1, Integer::sum);
        }
        return placeholder;
    }

    /** @param encode how a value must be written in this text */
    String restore(String text, UnaryOperator<String> encode) {
        return PLACEHOLDER.matcher(text).replaceAll(match -> {
            String value = values.get(match.group());
            return Matcher.quoteReplacement(value == null ? match.group() : encode.apply(value));
        });
    }

    /** @return where the part starts that could still become a placeholder when more text follows */
    static int startOfUnfinished(String text) {
        Matcher matcher = UNFINISHED.matcher(text);
        return matcher.find() ? matcher.start() : text.length();
    }

    /** @return how many different values of each kind were hidden */
    Map<Detector.Kind, Integer> counts() {
        return counts;
    }
}
