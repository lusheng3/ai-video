package com.dovideo.client.impl;

import com.dovideo.client.AiClientException;
import com.dovideo.config.AppProperties;
import com.dovideo.util.ExponentialBackoffRetry;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiCompatibleAsrClientTest {

    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    private record StubReply(int code, String body) {
    }

    private Deque<StubReply> replies;
    private List<Request> capturedRequests;
    private List<Long> sleeps;
    private OpenAiCompatibleAsrClient client;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        replies = new ArrayDeque<>();
        capturedRequests = new ArrayList<>();
        sleeps = new ArrayList<>();

        OkHttpClient stubClient = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    Request req = chain.request();
                    capturedRequests.add(req);
                    StubReply reply = replies.pollFirst();
                    return new Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(reply.code())
                            .message("stub")
                            .body(ResponseBody.create(reply.body(), JSON_MEDIA))
                            .build();
                })
                .build();

        AppProperties props = new AppProperties();
        props.getAi().getAsr().setBaseUrl("https://api.siliconflow.cn/v1/");
        props.getAi().getAsr().setApiKey("asr-test-key");
        props.getAi().getAsr().setModel("FunAudioLLM/SenseVoiceSmall");

        ExponentialBackoffRetry retry = new ExponentialBackoffRetry(3, 1000L, sleeps::add);
        client = new OpenAiCompatibleAsrClient(stubClient, props, retry);
    }

    @Test
    void shouldStreamAudioFileAndReturnTrimmedText() throws Exception {
        Path wav = tempDir.resolve("segment_000.wav");
        Files.write(wav, "RIFF-mock-wav-bytes".getBytes(StandardCharsets.UTF_8));
        replies.addLast(new StubReply(200, "{\"text\":\"  大家好，今天讲解分布式锁。  \"}"));

        String text = client.transcribe(wav);

        assertEquals("大家好，今天讲解分布式锁。", text);
        assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions",
                capturedRequests.get(0).url().toString());
        assertEquals("Bearer asr-test-key", capturedRequests.get(0).header("Authorization"));
    }

    @Test
    void shouldAllowSilentAudioSegmentReturningEmptyTextWithoutRetrying() throws Exception {
        Path silentWav = tempDir.resolve("segment_001_silent.wav");
        Files.write(silentWav, "RIFF-silent".getBytes(StandardCharsets.UTF_8));
        replies.addLast(new StubReply(200, "{\"text\":\"\"}"));

        String text = client.transcribe(silentWav);

        assertEquals("", text);
        assertEquals(0, sleeps.size());
        assertEquals(1, capturedRequests.size());
    }

    @Test
    void shouldTreatMissingTextFieldAsRetryableGatewayAnomaly() throws Exception {
        Path wav = tempDir.resolve("segment_002.wav");
        Files.write(wav, "RIFF-data".getBytes(StandardCharsets.UTF_8));
        replies.addLast(new StubReply(200, "{}"));
        replies.addLast(new StubReply(200, "{}"));
        replies.addLast(new StubReply(200, "{}"));

        AiClientException ex = assertThrows(AiClientException.class, () -> client.transcribe(wav));

        assertTrue(ex.isRetryable());
        assertEquals(List.of(1000L, 2000L), sleeps);
    }
}
