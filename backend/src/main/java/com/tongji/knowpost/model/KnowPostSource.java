package com.tongji.knowpost.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/** A current database read, independent of the feed, detail caches and search indices. */
public record KnowPostSource(Long id, Long creatorId, String status, String visible, String title,
                             String contentUrl, String contentSha256, String contentEtag, long revision) {
    public boolean isPublic() {
        return "published".equals(status) && "public".equals(visible);
    }

    public String version() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : Arrays.asList(id.toString(), String.valueOf(creatorId), status, visible,
                    title, contentUrl, contentSha256, contentEtag, Long.toString(revision))) {
                if (field != null) {
                    byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                    digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
                    digest.update((byte) ':');
                    digest.update(bytes);
                } else {
                    digest.update((byte) '-');
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
