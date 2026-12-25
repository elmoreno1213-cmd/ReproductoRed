package com.hyperv.djremoto;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class ServerClient {
    private static final String TOKEN = "token";

    private ServerClient() { }

    static String token(Context context) {
        return context.getSharedPreferences(MediaControlService.PREFERENCES, Context.MODE_PRIVATE)
                .getString(TOKEN, "");
    }

    static void saveToken(Context context, String token) {
        context.getSharedPreferences(MediaControlService.PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(TOKEN, token).apply();
    }

    static HttpURLConnection open(String base, String path, String token) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        if (!token.isEmpty())
            connection.setRequestProperty("Authorization", "Bearer " + token);
        return connection;
    }

    static String newNonce() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return hex(bytes);
    }

    static JSONObject hello(String base, String nonce, int timeout) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = open(base, "/api/hello?nonce=" + nonce, "");
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            JSONObject response = readJson(connection);
            if (!"dj-remoto".equals(response.optString("app")))
                throw new IllegalStateException("El dispositivo no es un servidor DJ Remoto.");
            return response;
        } finally {
            if (connection != null)
                connection.disconnect();
        }
    }

    // True only if the server knows the pairing token for this exact address.
    static boolean proves(JSONObject hello, String base, String nonce, String token)
            throws GeneralSecurityException {
        if (token.isEmpty())
            return false;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String message = nonce + "|" + base.substring("http://".length());
        String expected = hex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                hello.optString("proof").getBytes(StandardCharsets.UTF_8));
    }

    static void verify(String base, String token) throws Exception {
        String nonce = newNonce();
        if (!proves(hello(base, nonce, 4000), base, nonce, token))
            throw new IllegalStateException(
                    "El PC no reconoce este móvil. Pulsa «Conectar al PC» para emparejarlo.");
    }

    static JSONObject readJson(HttpURLConnection connection) throws IOException, JSONException {
        int statusCode = connection.getResponseCode();
        InputStream stream = statusCode >= 200 && statusCode < 300
                ? connection.getInputStream() : connection.getErrorStream();
        StringBuilder response = new StringBuilder();
        if (stream != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                char[] buffer = new char[8192];
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    response.append(buffer, 0, count);
                    if (response.length() > 4_000_000)
                        throw new IOException("Respuesta demasiado grande.");
                }
            }
        }
        if (statusCode < 200 || statusCode >= 300) {
            String message;
            try {
                JSONObject error = new JSONObject(response.toString());
                message = error.optString("error", error.optString("detail",
                        error.optString("title", "Error HTTP " + statusCode)));
            } catch (JSONException exception) {
                message = "Error HTTP " + statusCode;
            }
            throw new IllegalStateException(message);
        }
        return new JSONObject(response.toString());
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes)
            result.append(String.format(Locale.ROOT, "%02X", value & 0xff));
        return result.toString();
    }
}
