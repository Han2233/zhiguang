package com.tongji.knowpost.service.impl;

import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import com.tongji.counter.service.UserCounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.llm.rag.RagIndexService;
import com.tongji.relation.outbox.OutboxMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KnowPostPublishTest {
    private static final long AUTHOR = 11L;
    private static final long POST = 42L;
    @Mock private KnowPostMapper posts;
    @Mock private UserCounterService counters;
    @Mock private RagIndexService ragIndex;
    @Mock private OutboxMapper outbox;
    @InjectMocks private KnowPostServiceImpl service;

    @Test
    void retryOfOwnPublishedPostSucceedsWithoutRepeatingSideEffects() {
        existing(AUTHOR, "published");
        service.publish(AUTHOR, POST);
        verifyReadAfterFailedTransition();
    }

    @ParameterizedTest
    @CsvSource({"11,deleted", "22,draft", "22,published"})
    void deletedOrOtherAuthorsPostCannotBePublished(long owner, String status) {
        existing(owner, status);
        assertEquals(ErrorCode.BAD_REQUEST, assertThrows(BusinessException.class,
                () -> service.publish(AUTHOR, POST)).getErrorCode());
        verifyReadAfterFailedTransition();
    }

    @Test
    void missingPostIsRejectedWithoutSideEffects() {
        assertEquals(ErrorCode.BAD_REQUEST, assertThrows(BusinessException.class,
                () -> service.publish(AUTHOR, POST)).getErrorCode());
        verifyReadAfterFailedTransition();
    }

    private void existing(long owner, String status) {
        when(posts.findById(POST)).thenReturn(KnowPost.builder().id(POST).creatorId(owner).status(status).build());
    }

    private void verifyReadAfterFailedTransition() {
        verify(posts).publish(POST, AUTHOR);
        verify(posts).findById(POST);
        verifyNoMoreInteractions(posts);
        verifyNoInteractions(counters, ragIndex, outbox);
    }
}
