package com.tongji.llm.rag;

import com.tongji.storage.config.OssProperties;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** Fetch the stored object, never an address supplied in an assistant request. */
@Component
public class ArticleBodyReader {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Pattern SAMPLE = Pattern.compile(
            "http://(?:127\\.0\\.0\\.1|localhost):5173/demo-community-v1/posts/[a-z0-9-]+/content\\.md");
    private final String prefix;
    private final RestTemplate http;

    public ArticleBodyReader(OssProperties oss) {
        String domain = oss.getPublicDomain();
        if (domain == null || domain.isBlank()) {
            domain = "https://" + oss.getBucket() + "." + oss.getEndpoint();
        }
        prefix = domain.replaceAll("/+$", "") + "/";
        var factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(6000);
        http = new RestTemplate(factory);
    }

    public String read(String url, String expectedSha) {
        if (url == null || expectedSha == null || !expectedSha.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException("Missing article fingerprint");
        }
        URI uri = URI.create(url);
        boolean trusted = SAMPLE.matcher(url).matches()
                || (url.startsWith(prefix) && uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())));
        if (!trusted || !uri.normalize().equals(uri)) {
            throw new IllegalArgumentException("Unsupported article location");
        }
        return http.execute(uri, HttpMethod.GET, null, response -> {
            if (!response.getStatusCode().is2xxSuccessful()) throw new IOException("Unexpected article response");
            byte[] bytes = response.getBody().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES || !expectedSha.equalsIgnoreCase(sha256(bytes))) {
                throw new IOException("Article differs from stored version");
            }
            String markdown = new String(bytes, StandardCharsets.UTF_8);
            return markdown.startsWith("\uFEFF") ? markdown.substring(1) : markdown;
        });
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
