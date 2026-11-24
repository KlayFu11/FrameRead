package com.example.server.utils;

import com.example.server.service.AgentExecutionBudget;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddingUtilsBudgetTest {
    @Test
    void successfulResponseSettlesKnownUsageEvenWhenTheBudgetExpiresBeforeReturn() {
        Buffer responseJson = new Buffer().writeUtf8("{\"data\":[{\"embedding\":[0.25,0.5]}]}");
        long responseBytes = responseJson.size();
        ResponseBody body = new ResponseBody() {
            @Override public MediaType contentType() { return MediaType.get("application/json"); }
            @Override public long contentLength() { return responseBytes; }

            @Override public BufferedSource source() {
                try {
                    while (AgentExecutionBudget.remainingMillis() > 0) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
                    }
                } catch (AgentExecutionBudget.DeadlineExceededException expired) {
                    // 在有效 HTTP 回执已返回后，让读取响应体跨过阶段时限。
                }
                return responseJson;
            }
        };
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build())
                .build();
        var embedding = new EmbeddingUtils("fixture", "http://127.0.0.1", "fixture", 1_000, 0, null, client);

        try (var ignored = AgentExecutionBudget.open(1_000)) {
            assertThrows(AgentExecutionBudget.DeadlineExceededException.class, () -> embedding.embed("some text"));
            assertEquals(new AgentExecutionBudget.Usage(1, 3, 0.003, 0), AgentExecutionBudget.usage());
        }
    }
}
