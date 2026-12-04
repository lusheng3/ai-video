package com.dovideo.client.impl;

import com.dovideo.client.AiClientException;
import com.dovideo.client.dto.SummaryResult;
import com.dovideo.config.AppProperties;
import com.dovideo.util.ExponentialBackoffRetry;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiCompatibleLlmClientTest {

    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    private record StubReply(int statusCode, String body) {
    }

    private Deque<StubReply> replies;
    private List<Request> capturedRequests;
    private List<String> capturedBodies;
    private AppProperties appProperties;
    private List<Long> sleeps;
    private OpenAiCompatibleLlmClient client;

    @BeforeEach
    void setUp() {
        replies = new ArrayDeque<>();
        capturedRequests = new ArrayList<>();
        capturedBodies = new ArrayList<>();

        OkHttpClient stubbedHttpClient = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    Request req = chain.request();
                    capturedRequests.add(req);
                    if (req.body() != null) {
                        Buffer buffer = new Buffer();
                        req.body().writeTo(buffer);
                        capturedBodies.add(buffer.readString(StandardCharsets.UTF_8));
                    }
                    StubReply reply = replies.pollFirst();
                    if (reply == null) {
                        throw new AssertionError("No stubbed HTTP response remaining for " + req.url());
                    }
                    return new Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(reply.statusCode())
                            .message("stub")
                            .body(ResponseBody.create(reply.body(), JSON_MEDIA))
                            .build();
                })
                .build();

        appProperties = new AppProperties();
        appProperties.getAi().getLlm().setBaseUrl("https://api.deepseek.com/");
        appProperties.getAi().getLlm().setApiKey("test-key");
        appProperties.getAi().getLlm().setModel("deepseek-chat");

        sleeps = new ArrayList<>();
        ExponentialBackoffRetry retry = new ExponentialBackoffRetry(3, 1000L, sleeps::add);
        client = new OpenAiCompatibleLlmClient(stubbedHttpClient, appProperties, retry);
    }

    @Test
    void shouldParseStructuredJsonSummary() {
        String llmContent = """
                {"summary":"本视频讲解前序遍历。","keyPoints":["根-左-右","递归实现"],"chapters":[{"title":"定义","startTime":"00:00","endTime":"02:30","content":"讲解遍历顺序"}]}
                """;
        replies.addLast(new StubReply(200, wrapChatResponse(llmContent, 1234)));

        SummaryResult result = client.summarize("00:00 今天讲前序遍历...", "提炼核心考点");

        assertEquals("本视频讲解前序遍历。", result.getSummary());
        assertEquals(2, result.getKeyPoints().size());
        assertEquals(1, result.getChapters().size());
        assertEquals("定义", result.getChapters().get(0).getTitle());
        assertEquals(1234, result.getTokenCost());
        assertEquals(0, sleeps.size());
        assertEquals("https://api.deepseek.com/chat/completions", capturedRequests.get(0).url().toString());
        assertEquals("Bearer test-key", capturedRequests.get(0).header("Authorization"));
    }

    @Test
    void shouldRetryOn429ThenSucceed() {
        String llmContent = "{\"summary\":\"重试成功\",\"keyPoints\":[],\"chapters\":[]}";
        replies.addLast(new StubReply(429, "rate limited"));
        replies.addLast(new StubReply(200, wrapChatResponse(llmContent, 10)));

        SummaryResult result = client.summarize("transcript", "goal");

        assertEquals("重试成功", result.getSummary());
        assertEquals(List.of(1000L), sleeps);
        assertEquals(2, capturedRequests.size());
    }

    @Test
    void shouldNotRetryOn401AndThrowImmediately() {
        replies.addLast(new StubReply(401, "unauthorized"));

        AiClientException ex = assertThrows(AiClientException.class,
                () -> client.summarize("transcript", "goal"));

        assertFalse(ex.isRetryable());
        assertEquals(401, ex.getHttpStatus());
        assertEquals(List.of(), sleeps);
        assertEquals(1, capturedRequests.size());
    }

    @Test
    void shouldStripMarkdownFencesAroundJson() {
        String llmContent = "```json\n{\"summary\":\"带围栏\",\"keyPoints\":[\"a\"],\"chapters\":[]}\n```";
        replies.addLast(new StubReply(200, wrapChatResponse(llmContent, 5)));

        SummaryResult result = client.summarize("t", "g");

        assertEquals("带围栏", result.getSummary());
        assertTrue(result.getKeyPoints().contains("a"));
    }

    @Test
    void shouldRetryWhenModelOutputsMalformedJsonOnce() {
        String malformedResponse = """
                {"choices":[{"message":{"content":"{\\"summary\\":\\"未闭合"}}],"usage":{"total_tokens":10}}
                """;
        String validContent = "{\"summary\":\"第二次格式修复成功\",\"keyPoints\":[\"p1\"],\"chapters\":[]}";

        replies.addLast(new StubReply(200, malformedResponse));
        replies.addLast(new StubReply(200, wrapChatResponse(validContent, 40)));

        SummaryResult result = client.summarize("00:00 测试内容", "总结");

        assertEquals("第二次格式修复成功", result.getSummary());
        assertEquals(List.of(1000L), sleeps);
        assertEquals(2, capturedRequests.size());
    }

    @Test
    void shouldUseMapReduceHierarchicalSummarizationForVeryLongTranscript() {
        String map1 = "{\"summary\":\"上半场核心\",\"keyPoints\":[\"考点A\"],\"chapters\":[{\"title\":\"第一章\",\"startTime\":\"00:00\",\"endTime\":\"45:00\",\"content\":\"基础概念\"}]}";
        String map2 = "{\"summary\":\"下半场划重点\",\"keyPoints\":[\"期末必考B\"],\"chapters\":[{\"title\":\"期末重点\",\"startTime\":\"45:00\",\"endTime\":\"01:30:00\",\"content\":\"压轴公式\"}]}";
        String reduced = "{\"summary\":\"全片完整总结（含期末重点）\",\"keyPoints\":[\"考点A\",\"期末必考B\"],\"chapters\":[{\"title\":\"第一章\",\"startTime\":\"00:00\",\"endTime\":\"45:00\",\"content\":\"基础概念\"},{\"title\":\"期末重点\",\"startTime\":\"45:00\",\"endTime\":\"01:30:00\",\"content\":\"压轴公式\"}]}";

        replies.addLast(new StubReply(200, wrapChatResponse(map1, 500)));
        replies.addLast(new StubReply(200, wrapChatResponse(map2, 600)));
        replies.addLast(new StubReply(200, wrapChatResponse(reduced, 300)));

        StringBuilder longTranscript = new StringBuilder();
        for (int i = 0; i < 450; i++) {
            longTranscript.append("[00:00-05:00]\n这里是长视频课程逐字稿段落内容，用于验证超过两万四千字阈值时的分段分层总结能力，绝不丢弃后半节课内容。\n\n");
        }
        assertTrue(longTranscript.length() > 24000);

        SummaryResult result = client.summarize(longTranscript.toString(), "提炼全片与期末重点");

        assertEquals("全片完整总结（含期末重点）", result.getSummary());
        assertEquals(2, result.getChapters().size());
        assertEquals(1400, result.getTokenCost());
        assertEquals(3, capturedRequests.size());
        assertTrue(capturedBodies.get(2).contains("期末必考B"));
    }

    private static String wrapChatResponse(String content, int tokens) {
        return """
                {"choices":[{"message":{"role":"assistant","content":%s}}],"usage":{"total_tokens":%d}}
                """.formatted(com.alibaba.fastjson2.JSON.toJSONString(content), tokens);
    }
}
