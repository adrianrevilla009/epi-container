package dev.epi.controlplane;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** What the AI provider charges, in US dollars for a million tokens, by model. */
@ConfigurationProperties("epi")
record AiPrices(Map<String, Price> aiPrices) {

    record Price(BigDecimal input, BigDecimal output, BigDecimal cacheWrite, BigDecimal cacheWriteHour, BigDecimal cacheRead) {}

    record Tokens(long input, long output, long cacheWrite, long cacheWriteHour, long cacheRead) {}

    BigDecimal cost(String model, Tokens tokens) {
        Price price = aiPrices.keySet().stream()
                .filter(model::startsWith)
                .max(Comparator.comparingInt(String::length))
                .map(aiPrices::get)
                // Not too little for one that is not listed, because the monthly limit relies on it.
                .orElseGet(() -> aiPrices.values().stream().max(Comparator.comparing(Price::output)).orElseThrow());
        return price.input().multiply(BigDecimal.valueOf(tokens.input()))
                .add(price.output().multiply(BigDecimal.valueOf(tokens.output())))
                .add(price.cacheWrite().multiply(BigDecimal.valueOf(tokens.cacheWrite())))
                .add(price.cacheWriteHour().multiply(BigDecimal.valueOf(tokens.cacheWriteHour())))
                .add(price.cacheRead().multiply(BigDecimal.valueOf(tokens.cacheRead())))
                .movePointLeft(6);
    }
}
