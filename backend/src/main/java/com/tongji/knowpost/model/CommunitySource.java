package com.tongji.knowpost.model;

/** Only returned for currently public, published articles. Never derived from a search card. */
public record CommunitySource(Long id, Long creatorId, String title, String author, String description,
                              String tags, String contentUrl, String contentSha256, String contentEtag,
                              long revision) {
    public String version() {
        return new KnowPostSource(id, creatorId, "published", "public", title, contentUrl,
                contentSha256, contentEtag, revision).version();
    }
}
