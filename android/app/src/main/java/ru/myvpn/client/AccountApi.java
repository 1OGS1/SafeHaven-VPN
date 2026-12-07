package ru.myvpn.client;

import android.net.Network;
import org.json.JSONObject;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

final class AccountApi {
    static final class Failure extends Exception {
        final int status;
        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    static JSONObject json(Object... pairs) throws Exception {
        JSONObject result = new JSONObject();
        for (int index = 0; index < pairs.length; index += 2) {
            result.put((String) pairs[index], pairs[index + 1]);
        }
        return result;
    }

    static String address(String input) throws Failure {
        try {
            URI uri = URI.create(input.trim());
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null &&
                uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null) {
                return uri.toASCIIString().replaceAll("/+$", "");
            }
        } catch (IllegalArgumentException ignored) { }
        throw new Failure(0, "Укажи HTTPS-адрес API.");
    }

    static JSONObject call(String base, String endpoint, JSONObject body, String token) throws Exception {
        return call(base, endpoint, body, token, null);
    }

    static JSONObject call(String base, String endpoint, JSONObject body, String token, Network network) throws Exception {
        var url = URI.create(address(base) + endpoint).toURL();
        HttpURLConnection connection = (HttpURLConnection) (network == null ? url.openConnection()
            : network.openConnection(url));
        try {
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(payload.length);
                try (var output = connection.getOutputStream()) { output.write(payload); }
            }
            int status = connection.getResponseCode();
            if (status == 401) throw new Failure(status, "Войди по почте ещё раз.");
            if (status < 200 || status >= 300) {
                try (InputStream input = connection.getErrorStream()) {
                    String error = input == null ? "" :
                        new JSONObject(new String(input.readNBytes(8192), StandardCharsets.UTF_8)).optString("error");
                    String message = switch (error) {
                        case "invalid_email" -> "Проверь адрес почты.";
                        case "invalid_code" -> "Код неверный или истёк.";
                        case "try_later" -> "Слишком много запросов. Попробуй позже.";
                        case "mail_unavailable" -> "Сервер не смог отправить письмо.";
                        case "panel_unavailable" -> "Сервер VPN временно недоступен.";
                        default -> "API вернул ошибку.";
                    };
                    throw new Failure(status, message);
                }
            }
            try (InputStream input = connection.getInputStream()) {
                return new JSONObject(new String(input.readNBytes(16384), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    static String balance(JSONObject access) throws Exception {
        if (access.optBoolean("unlimited")) return "Безлимитный трафик";
        String date = DateTimeFormatter.ofPattern("dd.MM")
            .withZone(ZoneId.of("Europe/Moscow")).format(Instant.parse(access.getString("renewsAt")));
        return String.format(Locale.forLanguageTag("ru"), "Осталось %.2f из %.0f ГБ. Обновление %s.",
            access.getLong("remainingBytes") / 1e9, access.getLong("quotaBytes") / 1e9, date);
    }
}

