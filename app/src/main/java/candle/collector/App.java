
package candle.collector;

import java.io.Console;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.ChronoUnit;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import io.github.jy2694.tossinvest.model.auth.OAuth2TokenResponse;
import io.github.jy2694.tossinvest.model.common.Currency;
import io.github.jy2694.tossinvest.model.market.Candle;
import io.github.jy2694.tossinvest.model.market.CandleInterval;
import io.github.jy2694.tossinvest.model.market.CandlePageResponse;

public class App {
    private static final String BASE_URL = "https://openapi.tossinvest.com";
    private static final int PAGE_SIZE = 200;
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalDate START_DATE = LocalDate.of(2024, 1, 1);
    private static final Duration DEFAULT_RATE_LIMIT_WAIT = Duration.ofSeconds(5);
    private static final DateTimeFormatter FILE_DATE_FORMAT =
            DateTimeFormatter.BASIC_ISO_DATE;
    private static final DateTimeFormatter LOG_TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] args) {
        Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8);

        String clientId = valueOrPrompt(scanner, "TOSS_CLIENT_ID", "Toss client ID");
        String clientSecret = valueOrPromptSecret(scanner, "TOSS_CLIENT_SECRET", "Toss client secret");
        List<String> symbols = args.length > 0
                ? parseSymbols(String.join(",", args))
                : parseSymbols(promptRequired(scanner, "Tickers (comma or space separated, ex: AAPL, MSFT, 005930)"));
        if (symbols.isEmpty()) {
            throw new IllegalArgumentException("At least one ticker is required.");
        }

        LocalDate endDate = LocalDate.now(DEFAULT_ZONE);
        OffsetDateTime start = START_DATE.atStartOfDay(DEFAULT_ZONE).toOffsetDateTime();
        OffsetDateTime end = ZonedDateTime.now(DEFAULT_ZONE).toOffsetDateTime();
        Path outputDir = Path.of("output").toAbsolutePath().normalize();

        TossCandleApi api = new TossCandleApi(clientId, clientSecret);

        log("Collecting " + symbols.size() + " ticker(s) from "
                + START_DATE.format(FILE_DATE_FORMAT) + " to " + endDate.format(FILE_DATE_FORMAT));
        for (String symbol : symbols) {
            log("Collecting " + symbol + " 1m candles from " + start + " to " + end);
            List<Candle> minuteCandles = collectCandles(api, symbol, CandleInterval.ONE_MINUTE, start, end);
            Map<String, List<Candle>> intervalCandles = aggregateIntervals(minuteCandles);
            intervalCandles.put("1m", minuteCandles);

            for (String interval : List.of("1m", "5m", "10m", "30m", "1h", "1w", "1mo")) {
                List<Candle> candles = intervalCandles.get(interval);
                Path output = outputPath(outputDir, symbol, interval, START_DATE, endDate);
                log("Writing CSV: " + output);
                writeCsv(output, symbol, interval, candles);
                System.out.printf("%s: wrote %,d %s candles to %s%n",
                        symbol, candles.size(), interval, output);
            }
        }
    }

    private static List<Candle> collectCandles(
            TossCandleApi api,
            String symbol,
            CandleInterval interval,
            OffsetDateTime start,
            OffsetDateTime end) {
        Map<OffsetDateTime, Candle> collected = new HashMap<>();
        Set<String> seenCursors = new HashSet<>();
        String before = end.plusNanos(1).toString();
        int pages = 0;

        while (before != null && seenCursors.add(before)) {
            log("Requesting page " + (pages + 1) + " before=" + before);
            CandlePageResponse page = api.getCandles(symbol, interval, PAGE_SIZE, before);
            pages++;

            List<Candle> pageCandles = page.candles() == null ? List.of() : page.candles();
            if (pageCandles.isEmpty()) {
                break;
            }

            OffsetDateTime oldest = null;
            for (Candle candle : pageCandles) {
                OffsetDateTime timestamp = candle.timestamp();
                if (timestamp == null) {
                    continue;
                }
                if (oldest == null || timestamp.isBefore(oldest)) {
                    oldest = timestamp;
                }
                if (!timestamp.isBefore(start) && !timestamp.isAfter(end)) {
                    collected.putIfAbsent(timestamp, candle);
                }
            }

            log(String.format("Page %,d: received %,d, collected %,d",
                    pages, pageCandles.size(), collected.size()));

            if (oldest != null && !oldest.isAfter(start)) {
                break;
            }

            OffsetDateTime nextBefore = page.nextBefore();
            if (nextBefore == null) {
                break;
            }
            before = nextBefore.toString();
        }

        List<Candle> result = new ArrayList<>(collected.values());
        result.sort(Comparator.comparing(Candle::timestamp));
        return result;
    }

    private static Map<String, List<Candle>> aggregateIntervals(List<Candle> minuteCandles) {
        Map<String, List<Candle>> result = new HashMap<>();
        result.put("5m", aggregate(minuteCandles, "5m"));
        result.put("10m", aggregate(minuteCandles, "10m"));
        result.put("30m", aggregate(minuteCandles, "30m"));
        result.put("1h", aggregate(minuteCandles, "1h"));
        result.put("1w", aggregate(minuteCandles, "1w"));
        result.put("1mo", aggregate(minuteCandles, "1mo"));
        return result;
    }

    private static List<Candle> aggregate(List<Candle> minuteCandles, String interval) {
        List<Candle> sorted = new ArrayList<>(minuteCandles);
        sorted.sort(Comparator.comparing(Candle::timestamp));

        List<Candle> result = new ArrayList<>();
        CandleBuilder current = null;
        OffsetDateTime currentBucket = null;

        for (Candle candle : sorted) {
            OffsetDateTime bucket = bucketStart(candle.timestamp(), interval);
            if (current == null || !bucket.equals(currentBucket)) {
                if (current != null) {
                    result.add(current.toCandle());
                }
                currentBucket = bucket;
                current = new CandleBuilder(bucket, candle);
            } else {
                current.add(candle);
            }
        }

        if (current != null) {
            result.add(current.toCandle());
        }
        return result;
    }

    private static OffsetDateTime bucketStart(OffsetDateTime timestamp, String interval) {
        ZonedDateTime zoned = timestamp.atZoneSameInstant(DEFAULT_ZONE);
        return switch (interval) {
            case "5m" -> minuteBucket(zoned, 5);
            case "10m" -> minuteBucket(zoned, 10);
            case "30m" -> minuteBucket(zoned, 30);
            case "1h" -> zoned.truncatedTo(ChronoUnit.HOURS).toOffsetDateTime();
            case "1w" -> zoned
                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .truncatedTo(ChronoUnit.DAYS)
                    .toOffsetDateTime();
            case "1mo" -> zoned
                    .withDayOfMonth(1)
                    .truncatedTo(ChronoUnit.DAYS)
                    .toOffsetDateTime();
            default -> throw new IllegalArgumentException("Unsupported interval: " + interval);
        };
    }

    private static OffsetDateTime minuteBucket(ZonedDateTime timestamp, int minutes) {
        int bucketMinute = (timestamp.getMinute() / minutes) * minutes;
        return timestamp.truncatedTo(ChronoUnit.HOURS)
                .plusMinutes(bucketMinute)
                .toOffsetDateTime();
    }

    private static List<String> parseSymbols(String input) {
        Set<String> symbols = new LinkedHashSet<>();
        for (String part : input.split("[,\\s]+")) {
            String symbol = part.trim();
            if (!symbol.isBlank()) {
                symbols.add(symbol.toUpperCase());
            }
        }
        return new ArrayList<>(symbols);
    }

    private static String valueOrPrompt(Scanner scanner, String envName, String label) {
        String value = System.getenv(envName);
        if (value != null && !value.isBlank()) {
            return value.trim();
        }
        return promptRequired(scanner, label);
    }

    private static String valueOrPromptSecret(Scanner scanner, String envName, String label) {
        String value = System.getenv(envName);
        if (value != null && !value.isBlank()) {
            return value.trim();
        }

        Console console = System.console();
        if (console != null) {
            char[] secret = console.readPassword("%s: ", label);
            if (secret != null && secret.length > 0) {
                return new String(secret);
            }
        }
        return promptRequired(scanner, label);
    }

    private static String promptRequired(Scanner scanner, String label) {
        while (true) {
            String value = promptOptional(scanner, label);
            if (!value.isBlank()) {
                return value;
            }
            System.err.println("This value is required.");
        }
    }

    private static String promptOptional(Scanner scanner, String label) {
        System.out.println();
        System.out.println(label);
        System.out.print("> ");
        System.out.flush();
        if (!scanner.hasNextLine()) {
            throw new IllegalStateException(
                    "No interactive input is available. Run with './gradlew :app:run' from a terminal.");
        }
        String input = scanner.nextLine().trim();
        System.out.println();
        return input;
    }

    private static void log(String message) {
        System.err.printf("[%s] %s%n", LocalTime.now().format(LOG_TIME_FORMAT), message);
        System.err.flush();
    }

    private static Path outputPath(
            Path outputDir,
            String symbol,
            String interval,
            LocalDate startDate,
            LocalDate endDate) {
        String fileName = String.format(
                "%s_%s_%s_%s.csv",
                safeFilePart(symbol),
                safeFilePart(interval),
                startDate.format(FILE_DATE_FORMAT),
                endDate.format(FILE_DATE_FORMAT));
        return outputDir.resolve(fileName).normalize();
    }

    private static String safeFilePart(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static void writeCsv(
            Path outputPath,
            String symbol,
            String interval,
            List<Candle> candles) {
        try {
            Path parent = outputPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (var writer = Files.newBufferedWriter(outputPath, StandardCharsets.UTF_8)) {
                writer.write("symbol,interval,timestamp,open,high,low,close,volume,currency");
                writer.newLine();
                for (Candle candle : candles) {
                    writer.write(csvRow(
                            symbol,
                            interval,
                            value(candle.timestamp()),
                            value(candle.openPrice()),
                            value(candle.highPrice()),
                            value(candle.lowPrice()),
                            value(candle.closePrice()),
                            value(candle.volume()),
                            value(candle.currency())));
                    writer.newLine();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write CSV: " + outputPath, e);
        }
    }

    private static String csvRow(String... values) {
        StringJoiner joiner = new StringJoiner(",");
        for (String value : values) {
            joiner.add(csv(value));
        }
        return joiner.toString();
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        boolean quote = value.contains(",")
                || value.contains("\"")
                || value.contains("\n")
                || value.contains("\r");
        if (!quote) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String value(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String value(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }

    private static final class CandleBuilder {
        private final OffsetDateTime timestamp;
        private final BigDecimal openPrice;
        private BigDecimal highPrice;
        private BigDecimal lowPrice;
        private BigDecimal closePrice;
        private BigDecimal volume = BigDecimal.ZERO;
        private Currency currency;

        CandleBuilder(OffsetDateTime timestamp, Candle first) {
            this.timestamp = timestamp;
            this.openPrice = first.openPrice();
            this.highPrice = first.highPrice();
            this.lowPrice = first.lowPrice();
            this.closePrice = first.closePrice();
            this.currency = first.currency();
            addVolume(first.volume());
        }

        void add(Candle candle) {
            highPrice = max(highPrice, candle.highPrice());
            lowPrice = min(lowPrice, candle.lowPrice());
            closePrice = candle.closePrice();
            currency = candle.currency();
            addVolume(candle.volume());
        }

        Candle toCandle() {
            return new Candle(
                    timestamp,
                    openPrice,
                    highPrice,
                    lowPrice,
                    closePrice,
                    volume,
                    currency);
        }

        private void addVolume(BigDecimal value) {
            if (value != null) {
                volume = volume.add(value);
            }
        }

        private static BigDecimal max(BigDecimal left, BigDecimal right) {
            if (left == null) {
                return right;
            }
            if (right == null) {
                return left;
            }
            return left.max(right);
        }

        private static BigDecimal min(BigDecimal left, BigDecimal right) {
            if (left == null) {
                return right;
            }
            if (right == null) {
                return left;
            }
            return left.min(right);
        }
    }

    private static final class TossCandleApi {
        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        private final ObjectMapper objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .configure(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE, true)
                .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
        private final String clientId;
        private final String clientSecret;

        private String accessToken;
        private Instant tokenExpiresAt = Instant.EPOCH;

        TossCandleApi(String clientId, String clientSecret) {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
        }

        CandlePageResponse getCandles(
                String symbol,
                CandleInterval interval,
                int count,
                String before) {
            for (int authAttempt = 0; authAttempt < 2; authAttempt++) {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(buildUri("/api/v1/candles", Map.of(
                                "symbol", symbol,
                                "interval", interval.wireValue(),
                                "count", Integer.toString(count),
                                "before", before)))
                        .timeout(Duration.ofSeconds(20))
                        .header("Authorization", "Bearer " + accessToken())
                        .GET()
                        .build();

                ApiHttpResponse response = sendWithRateLimitRetry(request);
                if (response.statusCode() == 401 && authAttempt == 0) {
                    invalidateToken();
                    continue;
                }
                if (!isSuccessful(response.statusCode())) {
                    throw apiException("Candle request failed", response);
                }
                return readResult(response.body(), CandlePageResponse.class);
            }
            throw new IllegalStateException("Candle request failed after re-authentication.");
        }

        private String accessToken() {
            if (accessToken == null || Instant.now().isAfter(tokenExpiresAt.minusSeconds(60))) {
                authenticate();
            }
            return accessToken;
        }

        private void invalidateToken() {
            accessToken = null;
            tokenExpiresAt = Instant.EPOCH;
        }

        private void authenticate() {
            log("Authenticating with Toss Invest API");
            String formBody = "grant_type=client_credentials"
                    + "&client_id=" + encode(clientId)
                    + "&client_secret=" + encode(clientSecret);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/oauth2/token"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build();

            ApiHttpResponse response = sendWithRateLimitRetry(request);
            if (!isSuccessful(response.statusCode())) {
                throw apiException("Authentication failed", response);
            }

            try {
                OAuth2TokenResponse token = objectMapper.readValue(response.body(), OAuth2TokenResponse.class);
                accessToken = token.accessToken();
                tokenExpiresAt = Instant.now().plusSeconds(Math.max(0, token.expiresIn()));
                log("Authentication succeeded; token expires at " + tokenExpiresAt);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to parse authentication response.", e);
            }
        }

        private <T> T readResult(String body, Class<T> type) {
            try {
                JsonNode root = objectMapper.readTree(body);
                JsonNode result = root.get("result");
                if (result == null || result.isNull()) {
                    return null;
                }
                return objectMapper.treeToValue(result, type);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to parse API response.", e);
            }
        }

        private ApiHttpResponse sendWithRateLimitRetry(HttpRequest request) {
            int retries = 0;
            while (true) {
                ApiHttpResponse response = send(request);
                if (response.statusCode() != 429) {
                    return response;
                }

                retries++;
                Duration wait = retryAfter(response.headers());
                log(String.format("HTTP 429 received. Retrying after %s seconds (retry %,d).",
                        wait.toSeconds(), retries));
                sleep(wait);
            }
        }

        private ApiHttpResponse send(HttpRequest request) {
            try {
                HttpResponse<String> response = httpClient.send(
                        request,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new ApiHttpResponse(response.statusCode(), response.body(), response.headers());
            } catch (IOException e) {
                throw new UncheckedIOException("HTTP communication failed.", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("HTTP request interrupted.", e);
            }
        }

        private RuntimeException apiException(String prefix, ApiHttpResponse response) {
            String message = parseErrorMessage(response.body(), () -> "HTTP " + response.statusCode());
            return new IllegalStateException(prefix + ": HTTP " + response.statusCode() + " - " + message);
        }

        private String parseErrorMessage(String body, Supplier<String> fallback) {
            if (body == null || body.isBlank()) {
                return fallback.get();
            }
            try {
                JsonNode error = objectMapper.readTree(body).path("error");
                String code = error.path("code").asText("");
                String message = error.path("message").asText("");
                if (!code.isBlank() || !message.isBlank()) {
                    return (code + " " + message).trim();
                }
            } catch (IOException ignored) {
            }
            return fallback.get();
        }

        private static URI buildUri(String path, Map<String, String> query) {
            StringBuilder uri = new StringBuilder(BASE_URL).append(path);
            if (!query.isEmpty()) {
                StringJoiner joiner = new StringJoiner("&");
                query.forEach((key, value) -> joiner.add(encode(key) + "=" + encode(value)));
                uri.append('?').append(joiner);
            }
            return URI.create(uri.toString());
        }

        private static boolean isSuccessful(int statusCode) {
            return statusCode >= 200 && statusCode < 300;
        }

        private static String encode(String value) {
            return URLEncoder.encode(value, StandardCharsets.UTF_8);
        }

        private static Duration retryAfter(HttpHeaders headers) {
            return headers.firstValue("Retry-After")
                    .map(TossCandleApi::parseRetryAfter)
                    .orElse(DEFAULT_RATE_LIMIT_WAIT);
        }

        private static Duration parseRetryAfter(String value) {
            String trimmed = value.trim();
            try {
                long seconds = Long.parseLong(trimmed);
                return Duration.ofSeconds(Math.max(1, seconds));
            } catch (NumberFormatException ignored) {
            }

            try {
                ZonedDateTime retryTime = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME);
                Duration duration = Duration.between(ZonedDateTime.now(retryTime.getZone()), retryTime);
                return duration.isNegative() || duration.isZero() ? Duration.ofSeconds(1) : duration;
            } catch (DateTimeParseException ignored) {
                return DEFAULT_RATE_LIMIT_WAIT;
            }
        }

        private static void sleep(Duration duration) {
            try {
                Thread.sleep(duration.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting to retry.", e);
            }
        }
    }

    private record ApiHttpResponse(int statusCode, String body, HttpHeaders headers) {
    }
}
