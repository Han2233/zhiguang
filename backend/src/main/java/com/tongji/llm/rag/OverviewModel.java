package com.tongji.llm.rag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;

/** The current Spring AI DeepSeek request has no typed reasoning-effort field.
 * Restrict the extension to this client's streaming request encoder. */
final class OverviewModel {
    private OverviewModel() {}

    static DeepSeekApi api(String url, String key) {
        return api(url, key, false);
    }

    static DeepSeekApi api(String url, String key, boolean lowReasoning) {
        var plain = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        var module = new SimpleModule();
        module.addSerializer(DeepSeekApi.ChatCompletionRequest.class, new JsonSerializer<>() {
            @Override
            public void serialize(DeepSeekApi.ChatCompletionRequest request, JsonGenerator gen,
                                  SerializerProvider provider) throws IOException {
                ObjectNode body = plain.valueToTree(request);
                if (lowReasoning) body.put("reasoning_effort", "low");
                else body.putObject("thinking").put("type", "disabled");
                gen.writeTree(body);
            }
        });
        var encoder = new Jackson2JsonEncoder(plain.copy().registerModule(module));
        var web = WebClient.builder().codecs(c -> c.defaultCodecs().jackson2JsonEncoder(encoder));
        return DeepSeekApi.builder().baseUrl(url).apiKey(key).webClientBuilder(web).build();
    }
}
