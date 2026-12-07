package com.tongji.knowpost.listener;

import com.tongji.counter.event.CounterEvent;
import com.tongji.counter.service.UserCounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Apply post interaction changes to the author's received-like and received-favorite counters. */
@Component
@RequiredArgsConstructor
public class FeedCacheInvalidationListener {
    private final UserCounterService userCounterService;
    private final KnowPostMapper knowPostMapper;

    @EventListener
    public void onCounterChanged(CounterEvent event) {
        String metric = event.getMetric();
        if (!"knowpost".equals(event.getEntityType()) || !("like".equals(metric) || "fav".equals(metric))) {
            return;
        }
        try {
            KnowPost post = knowPostMapper.findById(Long.valueOf(event.getEntityId()));
            if (post != null && post.getCreatorId() != null) {
                if ("like".equals(metric)) {
                    userCounterService.incrementLikesReceived(post.getCreatorId(), event.getDelta());
                } else {
                    userCounterService.incrementFavsReceived(post.getCreatorId(), event.getDelta());
                }
            }
        } catch (Exception ignored) {
            // Preserve the best-effort author projection without failing the user's action.
        }
    }
}
