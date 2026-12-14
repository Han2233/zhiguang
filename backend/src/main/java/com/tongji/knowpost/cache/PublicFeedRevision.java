package com.tongji.knowpost.cache;

import com.tongji.knowpost.mapper.KnowPostMapper;
import org.springframework.stereotype.Component;

import java.util.OptionalLong;

/** Reads committed generations on every lookup. Writers advance them in the business transaction. */
@Component
public class PublicFeedRevision {
    private final KnowPostMapper mapper;
    private volatile boolean installed;

    public PublicFeedRevision(KnowPostMapper mapper) {
        this.mapper = mapper;
    }

    public OptionalLong current() {
        return revision("public");
    }

    public OptionalLong currentForAuthor(long creatorId) {
        return revision("mine:" + creatorId);
    }

    private OptionalLong revision(String scope) {
        return available() ? OptionalLong.of(mapper.feedRevision(scope)) : OptionalLong.empty();
    }

    public void advancePost(long postId, long creatorId) {
        if (available()) {
            mapper.advanceFeedRevisions(postId, creatorId);
        }
    }

    public void advanceAuthor(long creatorId) {
        if (available()) {
            mapper.advanceAuthorFeedRevisions(creatorId);
        }
    }

    public boolean supportsSourceRevision() {
        return available();
    }

    private boolean available() {
        if (!installed && mapper.hasFeedVersionTable()) {
            installed = true;
        }
        return installed;
    }
}
