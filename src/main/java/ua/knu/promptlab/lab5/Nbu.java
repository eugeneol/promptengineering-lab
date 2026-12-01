package ua.knu.promptlab.lab5;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ua.knu.promptlab.Config;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Лабораторна 5, бонус. Публічне API курсів валют Національного банку України (без ключа):
 * {@code GET https://bank.gov.ua/NBUStatService/v1/statdirectory/exchange?valcode=USD&date=YYYYMMDD&json} → масив об'єктів
 * r030, txt, rate, cc, exchangedate (порожній масив — курсу на цю дату немає). Інша адреса (наприклад, імітація) — LAB5_NBU_BASE_URL.
 */
public final class Nbu {

    public static final String DEFAULT_BASE = "https://bank.gov.ua";
    /** Лише ASCII: Java HttpClient відкидає заголовок з кирилицею (див. лабу 4, тест httpHeadersAreAscii). */
    public static final String USER_AGENT = "prompt-lab (educational project)";

    /** Один курс з відповіді НБУ. */
    public record Rate(int r030, String txt, double rate, String cc, String exchangedate) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();

    public Nbu(String base) {
        this.base = base == null || base.isBlank() ? DEFAULT_BASE : base.replaceAll("/+$", "");
    }

    public static Nbu fromSettings(String mockBase) {
        String b = Config.setting("LAB5_NBU_BASE_URL");
        return new Nbu(b != null ? b : mockBase);
    }

    public String base() {
        return base;
    }

    public URI url(String currency, String yyyymmdd) {
        return URI.create(base + "/NBUStatService/v1/statdirectory/exchange?valcode=" + URLEncoder.encode(currency, StandardCharsets.UTF_8)
                + "&date=" + URLEncoder.encode(yyyymmdd, StandardCharsets.UTF_8) + "&json");
    }

    public HttpRequest request(String currency, String yyyymmdd) {
        return HttpRequest.newBuilder(url(currency, yyyymmdd)).timeout(Duration.ofSeconds(20)).header("User-Agent", USER_AGENT)
                .header("Accept", "application/json").GET().build();
    }

    /** Розбір відповіді НБУ (масив). */
    public static List<Rate> parse(JsonNode arr) {
        List<Rate> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode o : arr) {
            out.add(new Rate(o.path("r030").asInt(), o.path("txt").asText(), o.path("rate").asDouble(), o.path("cc").asText(), o.path("exchangedate").asText()));
        }
        return out;
    }

    /**
     * Курс для моделі: {"currency", "date", "rate", "name", "source"} або {"error": …} (немає курсу, мережа, не 200).
     */
    public JsonNode rate(String currency, String yyyymmdd) {
        ObjectNode out = JSON.createObjectNode();
        try {
            HttpResponse<String> r = http.send(request(currency, yyyymmdd), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            out.put("http_status", r.statusCode());
            if (r.statusCode() != 200) return out.put("error", "НБУ відповів HTTP " + r.statusCode());
            List<Rate> rates = parse(JSON.readTree(r.body()));
            if (rates.isEmpty()) return out.put("error", "курсу " + currency + " на дату " + yyyymmdd + " немає (НБУ ще не встановив або неправильний код)");
            Rate x = rates.get(0);
            out.put("currency", x.cc()).put("name", x.txt()).put("date", x.exchangedate()).put("rate", x.rate()).put("source", "bank.gov.ua");
            return out;
        } catch (IOException e) {
            return out.put("error", "не вдалося звернутися до НБУ: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return out.put("error", "запит перервано");
        } catch (IllegalArgumentException e) {
            return out.put("error", "неправильні аргументи: " + e.getMessage());
        }
    }
}
