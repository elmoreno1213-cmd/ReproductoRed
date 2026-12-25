package com.hyperv.djremoto;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class ServerClient {
    private static final String TOKEN = "token";
    private static final String CERTIFICATE = "certificate_sha256";
    private static volatile String fingerprint = "";

    private ServerClient() { }

    static void initialize(Context context) {
        fingerprint = context.getSharedPreferences(MediaControlService.PREFERENCES, Context.MODE_PRIVATE)
                .getString(CERTIFICATE, "");
    }

    static void saveFingerprint(Context context, String value) {
        if (!value.matches("[0-9A-F]{64}"))
            throw new IllegalArgumentException("La huella del certificado no es válida.");
        if (!context.getSharedPreferences(MediaControlService.PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(CERTIFICATE, value).commit())
            throw new IllegalStateException("No se pudo guardar la huella del certificado.");
        fingerprint = value;
    }

    static boolean isTrusted(String value) {
        return value.equals(fingerprint);
    }

    private static SSLContext tls(String expected) throws GeneralSecurityException {
        X509TrustManager trust = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("No se admiten certificados de cliente.");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length != 1)
                    throw new CertificateException("Certificado de servidor no válido.");
                chain[0].checkValidity();
                if (expected != null) {
                    try {
                        String actual = hex(MessageDigest.getInstance("SHA-256")
                                .digest(chain[0].getEncoded()));
                        if (!MessageDigest.isEqual(
                                actual.getBytes(StandardCharsets.US_ASCII),
                                expected.getBytes(StandardCharsets.US_ASCII)))
                            throw new CertificateException("La huella del servidor ha cambiado.");
                    } catch (GeneralSecurityException exception) {
                        throw new CertificateException("No se pudo verificar el certificado.", exception);
                    }
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{trust}, new SecureRandom());
        return context;
    }

    // The untrusted connection reads only the certificate; no HTTP data is sent.
    static String probeFingerprint(String base, int timeout) throws Exception {
        URI uri = new URI(base);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 1)
            throw new IOException("Dirección HTTPS no válida.");
        try (SSLSocket socket = (SSLSocket) tls(null).getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), timeout);
            socket.setSoTimeout(timeout);
            socket.startHandshake();
            X509Certificate certificate = (X509Certificate) socket.getSession().getPeerCertificates()[0];
            return hex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        }
    }

    static String token(Context context) {
        return context.getSharedPreferences(MediaControlService.PREFERENCES, Context.MODE_PRIVATE)
                .getString(TOKEN, "");
    }

    static void saveToken(Context context, String token) {
        context.getSharedPreferences(MediaControlService.PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(TOKEN, token).apply();
    }

    static HttpURLConnection open(String base, String path, String token) throws IOException {
        String pinned = fingerprint;
        if (!pinned.matches("[0-9A-F]{64}"))
            throw new IOException("Primero confirma la huella del certificado en el PC.");
        URL url = new URL(base + path);
        if (!"https".equals(url.getProtocol()))
            throw new IOException("Solo se permiten conexiones HTTPS.");
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        try {
            connection.setSSLSocketFactory(tls(pinned).getSocketFactory());
        } catch (GeneralSecurityException exception) {
            throw new IOException("No se pudo configurar HTTPS.", exception);
        }
        connection.setHostnameVerifier((hostname, session) -> hostname.equalsIgnoreCase(url.getHost()));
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
        String message = nonce + "|" + base.substring("https://".length());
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
