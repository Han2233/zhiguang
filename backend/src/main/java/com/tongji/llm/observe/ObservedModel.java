package com.tongji.llm.observe;

import com.tongji.llm.dispatch.AiDispatch;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.HttpException;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import reactor.core.publisher.Flux;

/** Observe before ChatClient.content() drops metadata, without re-subscribing or buffering streams. */
public record ObservedModel(ChatModel delegate, String route) implements ChatModel {
    public static ChatClient client(ChatModel model, String route) {
        return ChatClient.builder(new ObservedModel(model, route)).build();
    }

    @Override public ChatOptions getDefaultOptions() { return delegate.getDefaultOptions(); }

    @Override public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.deferContextual(ctx -> AiDispatch.model(ctx, () -> {
            var trace = AiTrace.from(ctx);
            if (!trace.enabled()) return delegate.stream(prompt);
            // DeepSeek 1.0.3 sends once per stream subscription. ModelStream's retry subscribes afresh.
            String phase = ctx.getOrDefault(AiTrace.PHASE, trace.syncPhase());
            if (trace.governed()) return trace.guard(prompt, phase, route, () -> delegate.stream(prompt));
            var call = trace.call(phase, route, model(prompt));
            return Flux.defer(() -> delegate.stream(prompt))
                    .doOnNext(call::observe)
                    .doOnError(error -> call.end(AiTrace.cause(error)))
                    .doOnComplete(() -> call.end("success"))
                    .doOnCancel(() -> call.end("cancelled"));
        }));
    }

    private String model(Prompt prompt) {
        var options = prompt.getOptions();
        return options == null ? null : options.getModel();
    }

    // The synchronous SDK may retry internally. Only count the HTTP attempts inside this call.
    private static final ThreadLocal<Sync> SYNC = new ThreadLocal<>();
    private static final class Sync {
        final java.util.function.Supplier<ModelAttempt> start;
        ModelAttempt active;
        Sync(java.util.function.Supplier<ModelAttempt> start) { this.start = start; }
        ModelAttempt current() { return active == null ? (active = start.get()) : active; }
    }

    // Match Spring 6.1's HttpClients.createSystem() defaults. A RestClient interceptor is
    // outside Apache's own retry loop and misses a 429/503 followed by another send.
    public static HttpComponentsClientHttpRequestFactory attempts() {
        var client = HttpClients.custom().useSystemProperties()
                .addExecInterceptorAfter(ChainElement.RETRY.name(), "ai-attempt", (request, scope, chain) -> {
                    var sync = SYNC.get();
                    if (sync == null) return chain.proceed(request, scope);
                    if (sync.active != null) sync.active.end("retry");
                    var call = sync.active = sync.start.get();
                    try {
                        var response = chain.proceed(request, scope);
                        if (response.getCode() >= 400) call.end(AiTrace.status(response.getCode()));
                        return response;
                    } catch (java.io.IOException | HttpException | RuntimeException ex) {
                        call.end(AiTrace.cause(ex));
                        throw ex;
                    }
                }).build();
        return new HttpComponentsClientHttpRequestFactory(client);
    }

    @Override public ChatResponse call(Prompt prompt) {
        return AiDispatch.modelCall(() -> observedCall(prompt));
    }

    private ChatResponse observedCall(Prompt prompt) {
        var trace = AiTrace.current();
        if (!trace.enabled()) return delegate.call(prompt);
        Sync previous = SYNC.get();
        Sync sync = new Sync(() -> trace.call(trace.syncPhase(), route, model(prompt)));
        SYNC.set(sync);
        try {
            var response = delegate.call(prompt);
            sync.current().observe(response);
            sync.current().end("success");
            return response;
        } catch (RuntimeException failure) {
            if (sync.active != null) sync.active.end(AiTrace.cause(failure));
            throw failure;
        } finally {
            if (previous == null) SYNC.remove();
            else SYNC.set(previous);
        }
    }
}
