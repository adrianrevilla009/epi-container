package dev.epi.obfuscator;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds secrets and personal data in a text. This is best effort: it knows certain shapes,
 * so it can't find a name, a postal address or a password that looks like an ordinary word.
 */
final class Detector {

    enum Kind { SECRET, EMAIL, PHONE, CARD, IBAN, SSN }

    record Finding(int start, int end, Kind kind) {}

    /** @param group the part of the match to hide */
    private record Rule(Kind kind, Pattern pattern, int group, Predicate<String> check) {

        Rule(Kind kind, String pattern) {
            this(kind, Pattern.compile(pattern), 0, value -> true);
        }
    }

    /** Shorter values from the secrets file are too likely to be part of something else. */
    private static final int MIN_SECRET = 8;

    private static final Set<String> PUBLIC_DOMAINS = Set.of("example.com", "example.org", "example.net", "localhost");
    private static final Set<String> PUBLIC_NAMES = Set.of("git", "noreply", "no-reply");

    private static final List<Rule> RULES = List.of(
            new Rule(Kind.SECRET, "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
            new Rule(Kind.SECRET, "\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
            new Rule(Kind.SECRET, "\\bgh[pousr]_[A-Za-z0-9]{36,255}\\b"),
            new Rule(Kind.SECRET, "\\bgithub_pat_[A-Za-z0-9_]{40,255}\\b"),
            new Rule(Kind.SECRET, "\\bglpat-[A-Za-z0-9_-]{20,}"),
            new Rule(Kind.SECRET, "\\bnpm_[A-Za-z0-9]{36}\\b"),
            new Rule(Kind.SECRET, "\\bsk-[A-Za-z0-9_-]{20,}"),
            new Rule(Kind.SECRET, "\\b[sr]k_(?:live|test)_[A-Za-z0-9]{16,}\\b"),
            new Rule(Kind.SECRET, "\\bxox[abeoprs]-[A-Za-z0-9-]{10,}"),
            new Rule(Kind.SECRET, "\\bAIza[A-Za-z0-9_-]{35}"),
            new Rule(Kind.SECRET, "\\beyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}"),
            // The password in https://user:password@host
            new Rule(Kind.SECRET, Pattern.compile("\\b[a-z][a-z0-9+.-]*://[^\\s/:@\"']*:([^\\s/@\"'$<{]{3,})@"), 1, value -> true),
            // password = "..." and "api_key": "...", if the value does not look like a word or a reference
            new Rule(Kind.SECRET, Pattern.compile(
                    "(?i)(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|credentials?)[\"']?\\s*(?:=>|[:=])\\s*"
                            + "[\"']?([A-Za-z0-9+/_.~!@#%^&*-]{8,}={0,2})"), 1, Detector::looksRandom),
            new Rule(Kind.EMAIL, Pattern.compile(
                    "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,24}\\b"),
                    0, Detector::isPersonal),
            new Rule(Kind.IBAN, Pattern.compile("\\b[A-Z]{2}\\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,3})?\\b"),
                    0, Detector::isIban),
            new Rule(Kind.CARD, Pattern.compile("(?<![\\d.-])\\d(?:[ -]?\\d){12,18}(?![\\d-])"), 0, Detector::isCard),
            new Rule(Kind.SSN, "(?<![\\d-])(?!000|666|9)\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}(?![\\d-])"),
            new Rule(Kind.PHONE, Pattern.compile("(?<![\\w+])\\+[1-9](?:[ .()-]{0,2}\\d){7,14}(?!\\d)"), 0, value -> true),
            new Rule(Kind.PHONE, "(?<![\\d.-])\\(?[2-9]\\d{2}\\)?[ .-][2-9]\\d{2}[.-]\\d{4}(?![\\d-])"));

    private final List<String> knownSecrets;

    /** @param knownSecrets values that are secret whatever they look like */
    Detector(Collection<String> knownSecrets) {
        this.knownSecrets = knownSecrets.stream()
                .filter(value -> value.length() >= MIN_SECRET)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    /** @return what to hide, in order and without overlaps */
    List<Finding> find(String text) {
        List<Finding> found = new ArrayList<>();
        for (String secret : knownSecrets) {
            for (int at = text.indexOf(secret); at >= 0; at = text.indexOf(secret, at + secret.length())) {
                add(found, new Finding(at, at + secret.length(), Kind.SECRET));
            }
        }
        for (Rule rule : RULES) {
            Matcher matcher = rule.pattern().matcher(text);
            while (matcher.find()) {
                if (rule.check().test(matcher.group(rule.group()))) {
                    add(found, new Finding(matcher.start(rule.group()), matcher.end(rule.group()), rule.kind()));
                }
            }
        }
        found.sort(Comparator.comparingInt(Finding::start));
        return found;
    }

    /** Earlier rules are more certain, so what they found stays, unless a secret covers all of it. */
    private static void add(List<Finding> found, Finding added) {
        List<Finding> overlapping = found.stream()
                .filter(old -> old.start() < added.end() && added.start() < old.end())
                .toList();
        boolean coversAll = overlapping.stream()
                .allMatch(old -> added.start() <= old.start() && old.end() <= added.end());
        if (overlapping.isEmpty() || (added.kind() == Kind.SECRET && coversAll)) {
            found.removeAll(overlapping);
            found.add(added);
        }
    }

    private static boolean looksRandom(String value) {
        boolean digit = value.chars().anyMatch(Character::isDigit);
        boolean letter = value.chars().anyMatch(Character::isLetter);
        // user.password1 and process.env.KEY2 are code, and EPI_... is already hidden
        return digit && letter && !value.matches("[A-Za-z_]\\w*(\\.[A-Za-z_]\\w*)+") && !value.matches(Placeholders.SHAPE)
                && !value.startsWith("epi-secret-");
    }

    private static boolean isPersonal(String email) {
        int at = email.indexOf('@');
        String domain = email.substring(at + 1).toLowerCase();
        return !PUBLIC_NAMES.contains(email.substring(0, at).toLowerCase())
                && !PUBLIC_DOMAINS.contains(domain) && !domain.endsWith(".example") && !domain.endsWith(".invalid");
    }

    /** The Luhn check, which nine out of ten random numbers fail. */
    private static boolean isCard(String value) {
        String digits = value.replaceAll("\\D", "");
        if (digits.chars().distinct().count() < 2) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            sum += i % 2 == 0 ? digit : digit * 2 / 10 + digit * 2 % 10;
        }
        return sum % 10 == 0;
    }

    private static boolean isIban(String value) {
        String text = value.replace(" ", "");
        if (text.length() < 15 || text.length() > 34) {
            return false;
        }
        var number = new StringBuilder();
        (text.substring(4) + text.substring(0, 4)).chars().forEach(c -> number.append(Character.getNumericValue(c)));
        return new BigInteger(number.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }
}
