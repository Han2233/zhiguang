package com.tongji.knowpost.cache;

import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.profile.api.dto.ProfilePatchRequest;
import com.tongji.profile.service.impl.ProfileServiceImpl;
import com.tongji.user.domain.User;
import com.tongji.user.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class PublicFeedRevisionTest {
    @Test
    void legacySchemaCanBeMigratedWhileRunningAndCommittedRevisionsAreAlwaysReread() {
        KnowPostMapper mapper = mock(KnowPostMapper.class);
        PublicFeedRevision revision = new PublicFeedRevision(mapper);
        when(mapper.hasFeedVersionTable()).thenReturn(false, true);
        when(mapper.feedRevision("public")).thenReturn(0L, 1L);
        when(mapper.feedRevision("mine:25")).thenReturn(7L);

        assertEquals(OptionalLong.empty(), revision.current());
        assertEquals(OptionalLong.of(0), revision.current());
        assertEquals(OptionalLong.of(1), revision.current());
        assertEquals(OptionalLong.of(7), revision.currentForAuthor(25L));
        verify(mapper, times(2)).hasFeedVersionTable();
    }

    @Test
    void onlyProfileFieldsDisplayedOnFeedCardsAdvanceTheirGeneration() {
        UserMapper users = mock(UserMapper.class);
        User user = new User();
        user.setId(11L);
        when(users.findById(11L)).thenReturn(user);
        PublicFeedRevision revision = mock(PublicFeedRevision.class);
        ProfileServiceImpl profiles = new ProfileServiceImpl(users, revision);

        profiles.updateProfile(11L, new ProfilePatchRequest(null, "bio", null, null, null, null, null));
        verifyNoInteractions(revision);
        profiles.updateProfile(11L, new ProfilePatchRequest("Alice", null, null, null, null, null, null));
        profiles.updateProfile(11L, new ProfilePatchRequest(null, null, null, null, null, null, "[]"));
        profiles.updateAvatar(11L, "/avatar.jpg");
        verify(revision, times(3)).advanceAuthor(11L);
    }
}
