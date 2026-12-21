package com.tongji.llm.rag;

import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.observe.AiTrace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.comment.ReplyTrail.Turn;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.Source;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
public class PublicCommentAnswer {
    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final int MAX_JSON_LENGTH = 8_192;
    private static final String INSUFFICIENT = "单看这篇文章，我还确认不了这件事。";
    private static final String COMPARE_INSUFFICIENT = "这两篇里，我还没找到能直接对比的细节。";
    private static final Pattern TITLE = Pattern.compile("《([^《》\\r\\n]{1,256})》");
    private static final Pattern COMPARISON = Pattern.compile("比较|对比|相比|相同|同一|一样|异同|区别|差异|不同|一致|分别|哪个");

    private static final String SYSTEM = """
            你给知光评论区生成 JSON 数据，程序只会显示其中的回答字段。直接输出散文会导致整个回复无法显示。
            回答用简短自然的中文，先用一句话答到点上，必要时再补一个例子。
            像在评论里帮人搭把手，语气放轻松，顺着上条留言接话。问缘由就把这样做能解决什么讲透，问怎么办就说清先后和例外。
            对事不对人，纠正传闻时只说能确认到哪一步。别装熟、打趣、替人下判断或例行夸奖。
            trail 是这条回复实际接续的上文，最后一条是最近的真人留言。历史 AI 回复正文不提供，若追问依赖看不见的内容请简短澄清。passages 是公开文章原文。
            不要自称作者或声称联网、实测过。不给留言补上它没有的背景或身份。没有上文时不要凭空猜测提问对象。
            """ + ReplyContext.RULES + """
            按问题的实际意图选择下列一种格式，不得混用：
            1. 讨论某种做法、解释概念、提供示例或建议，可以运用稳定的通用知识和逻辑推理。
               {"explanation":"针对具体情境的解答"}。把建议说成建议，必要时用“如果…”明确假设。
               这种解释无需原文逐字写过，不强行引用，不提原文或作者。不能用于断言某次事件的事实或原因。
            2. 询问文章内容、作者观点、某个具体事件的事实或原因时，必须有对应原文。
               {"text":"有原文支持的回复","refs":[1,2]}。
               refs 填 1 到 3 个不同的 block 整数编号。系统将从对应文章提取原句，确保所选片段能直接证明回答里的每条事实。
               比较两篇文章须各引至少一处。留言里的传闻不算证据，不得用常识推断某次事件的真实原因。
               能部分核实时只答能证实的部分，并说清缺口。完全没有依据时输出 {"insufficient":true}。
            3. 仅当完全找不到追问对象，或者几种解读互相冲突、无法一起回答时，用 {"clarify":"想问的是哪一步？"}
               问一句具体的问题，尽量给出两个可能的选项。不要拆开一个连贯的做法让用户二选一。
            输出前核对这三个容易弄错的地方：
            · 当前对象。先从最后一句往回找最近一次明确选择或纠正。“没选、暂缓、已经排除”的选项不能当作当前对象。
              问哪一个就先点名选中的那一个，再给它对应的具体行动和条件，不要把已排除的选项也讲一遍。
              如果还不能确定，多种含义都很短就分别说，否则请对方指明对象。不要猜测某人为何这样安排。
            · 完整性。多问分开答，未知的只限于那一问。逐个对照物品、动作、用途、适用条件和例外，不能把不同选项的细节串起来。
              用材料中的准确名词，不把局部扩大成整体。没有提到的优点、地点、时间、动机、后续步骤一概不补。
            · 理由和出处。解释一条建议的好处时，直接点明做法和它避免的问题，不要说“作者说”“原文提到”。
              只有能从 passages 直接核对的事实才用 refs。引用必须逐字来自该 block，不能截取留言作引文。
            只输出上述 JSON。给读者看的回答字段内不用 Markdown、链接、引用编号或文章 ID。
            """;

    private final CommunityLibrary library;
    private final ObjectMapper json;
    private final ChatClient client;

    @Value("${zhiguang.qa.model:deepseek-flash}")
    private String model = "deepseek-flash";
    private ChatClient focusedClient;

    @Autowired
    void useFocusedChat(FocusedChat chat) {
        focusedClient = chat.client();
    }

    @Value("${zhiguang.qa.enabled:true}")
    private boolean enabled = true;

    public record Result(String body, List<Source> citations, List<CommunitySource> articles) {}

    private record Material(int block, String article, String content) {}

    public Result answer(long postId, String question, String parent, String root) {
        var trail = new ArrayList<Turn>();
        if (root != null) trail.add(new Turn("reader", root));
        if (parent != null) trail.add(new Turn("reader", parent));
        return answer(postId, question, trail);
    }

    public Result answer(long postId, String question, List<Turn> trail) {
        if (!enabled) throw new IllegalStateException("Public comment generation disabled");
        var trace = AiTrace.current();
        return Mono.fromCallable(() -> trace.time("retrieval", () -> articles(postId, question)))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(scope -> {
                    if (scope.missingTitle()) {
                        trace.outcome("refused", "insufficient");
                        return Mono.just(new Result("光看标题，我还没法确定该拿哪篇来比。",
                                List.of(), scope.rows()));
                    }
                    return library.read(scope.rows()).flatMap(articles ->
                            Mono.fromCallable(() -> {
                                trace.run("verify", () -> library.verify(scope.rows()));
                                return trace.time("retrieval", () -> EvidenceSpans.split(
                                        CommunityEvidence.forReply(articles, question, ReplyContext.hints(question, trail))));
                            }).subscribeOn(Schedulers.boundedElastic()))
                            .flatMap(evidence -> generate(question, trail, evidence, scope.rows()));
                }).flatMap(result -> Mono.fromCallable(() -> {
                    trace.run("verify", () -> library.verify(result.articles()));
                    return result;
                }).subscribeOn(Schedulers.boundedElastic()))
                .flux().transform(trace::deadline).singleOrEmpty()
                .contextWrite(trace::attach).contextWrite(AiDispatch::attach).block(TIMEOUT);
    }

    private record Scope(List<CommunitySource> rows, boolean missingTitle) {}

    private Scope articles(long postId, String question) {
        var current = library.current(List.of(postId)).getFirst();
        var names = TITLE.matcher(question);
        if (!COMPARISON.matcher(names.replaceAll(" ")).find()) return new Scope(List.of(current), false);
        var mentioned = names.reset().results().map(match -> match.group(1).strip())
                .filter(name -> !name.isEmpty() && !name.equals(current.title()))
                .distinct().limit(2).toList();
        if (mentioned.isEmpty()) return new Scope(List.of(current), false);
        if (mentioned.size() != 1) return new Scope(List.of(current), true);
        String requested = mentioned.getFirst();
        var exact = library.current(null).stream()
                .filter(row -> row.id() != postId && requested.equals(row.title()))
                .limit(2).toList();
        return exact.size() == 1 ? new Scope(List.of(current, exact.getFirst()), false)
                : new Scope(List.of(current), true);
    }

    private static final Pattern ASK_FOR_SOURCE = Pattern.compile(
            "原文|文中|作者.{0,6}(?:说|写|提到|提过|主张|认为|提及|观点)|文章.{0,6}(?:说|写|提到|提过|提及)|哪一?段|有何依据|出处");
    private static final Pattern ATTRIBUTION = Pattern.compile(
            "(?:原文|文中|文章[里中]?|作者).{0,5}(?:说|写|提到|给出|提过|主张|提及|明确|指出|建议|认为|表示|用的是)");

    private Mono<Result> generate(String question, List<Turn> trail, CommunityEvidence evidence,
                                  List<CommunitySource> rows) {
        var materials = new ArrayList<Material>();
        for (var block : evidence.blocks()) {
            var title = block.article().row().title();
            materials.add(new Material(materials.size() + 1, title == null ? "未命名知文" : title, block.passage().text()));
        }
        boolean requireSources = rows.size() > 1 || ASK_FOR_SOURCE.matcher(question).find();
        String payload;
        try {
            payload = json.writeValueAsString(Map.of("question", question, "trail", trail, "passages", materials));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid public comment prompt", invalid);
        }
        String format = requireSources ? "本题需要核对原文，只能使用第 2 种格式。" : """
                输出示例：若留言建议发车前留出换乘时间，读者追问“为什么”，输出
                {"explanation":"换乘需要步行和找站台。多留几分钟，即使上一班稍有延误，也更有机会赶上下一班。"}
                """;
        // Keep reasoning enabled for references to a thread or another article.
        ChatClient generator = trail.isEmpty() && !requireSources && focusedClient != null
                ? focusedClient : client;
        String instructions = SYSTEM + AssistantDialogue.SPEAKERS + AssistantDialogue.CHECKS
                + AssistantDialogue.chatStyle(question) + format + "只输出一个 JSON 对象，必须以 { 开始，以 } 结束。";
        return Flux.defer(() -> generator.prompt().system(instructions).user(payload)
                .options(DeepSeekChatOptions.builder().model(model).temperature(0.2).maxTokens(1536).build())
                .stream().content())
                .collect(StringBuilder::new, (out, chunk) -> {
                    if (chunk.length() > MAX_JSON_LENGTH - out.length()) throw invalidAnswer();
                    out.append(chunk);
                }).flatMap(raw -> Mono.deferContextual(ctx -> Mono.fromSupplier(() -> AiTrace.from(ctx)
                        .time("verify", () -> verifyAnswer(raw.toString(), evidence, rows, requireSources)))));
    }

    Result verifyAnswer(String raw, CommunityEvidence evidence, List<CommunitySource> rows) {
        return verifyAnswer(raw, evidence, rows, rows.size() > 1);
    }

    private Result verifyAnswer(String raw, CommunityEvidence evidence, List<CommunitySource> rows,
                                boolean requireSources) {
        JsonNode result;
        try {
            result = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(raw);
        } catch (JsonProcessingException invalid) {
            throw invalidAnswer();
        }
        if (result == null || !result.isObject()) throw invalidAnswer();
        if (result.size() == 1 && result.path("insufficient").isBoolean() && result.get("insufficient").booleanValue()) {
            return new Result(rows.size() == 1 ? INSUFFICIENT : COMPARE_INSUFFICIENT, List.of(), rows);
        }
        if (result.size() == 1 && (result.has("explanation") || result.has("clarify"))) {
            boolean clarify = result.has("clarify");
            String body = checkedText(result.path(clarify ? "clarify" : "explanation").textValue());
            if (clarify && (body.length() > 160 || !(body.endsWith("？") || body.endsWith("?")))) {
                throw invalidAnswer();
            }
            if (requireSources || ATTRIBUTION.matcher(body).find()) throw invalidAnswer();
            return new Result(body, List.of(), rows);
        }
        String text = result.path("text").textValue();
        if (result.has("refs") && result.size() == 2) {
            String answer = checkedText(text);
            var resolved = EvidenceSpans.resolve(result.get("refs"), evidence, "引用核验");
            if (resolved.isEmpty() || resolved.stream().map(Source::postId).distinct().count() != rows.size()) {
                throw invalidAnswer();
            }
            return new Result(answer, resolved, rows);
        }
        JsonNode refs = result.path("citations");
        if (result.size() != 2 || !refs.isArray() || refs.isEmpty() || refs.size() > 3) throw invalidAnswer();
        var citations = new ArrayList<Source>();
        String body = checkedText(text);
        for (JsonNode ref : refs) {
            JsonNode block = ref.path("block");
            String quote = ref.path("quote").textValue();
            if (!ref.isObject() || ref.size() != 2 || !block.isIntegralNumber() || !block.canConvertToInt() ||
                    block.intValue() < 1 || block.intValue() > evidence.blocks().size() || quote == null) {
                throw invalidAnswer();
            }
            // Existing passage checks restrict quotes to the verified bytes and their actual line span.
            var citation = evidence.blocks().get(block.intValue() - 1).citation("引用核验", quote);
            if (citation == null) throw invalidAnswer();
            if (!citations.contains(citation)) citations.add(citation);
        }
        if (rows.size() == 2 && citations.stream().map(Source::postId).distinct().count() != 2) {
            throw invalidAnswer();
        }
        return new Result(body, List.copyOf(citations), rows);
    }

    private static String checkedText(String text) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > 500 ||
                text.codePoints().anyMatch(cp -> cp == 0 || cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)) {
            throw invalidAnswer();
        }
        return text.strip();
    }

    private static IllegalStateException invalidAnswer() {
        return new IllegalStateException("Invalid public comment answer");
    }
}
