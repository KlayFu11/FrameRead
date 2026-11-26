package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddingUtilsProtocolTest {
    private static final String BASE = "http://localhost/api/v3";
    private static final String TEXT = "chunk with \"引文\"\nand a timestamp";

    @Test
    void arkPostsOneTypedTextItemAndReadsTheSingleEmbeddingObject() {
        var adapter = adapter(true, "{\"data\":{\"embedding\":[-0.125,0.5]}}", "ark-multimodal");
        assertEquals(List.of(-0.125, 0.5), adapter.embed(TEXT));
    }

    @Test
    void openaiStillPostsAStringAndReadsTheEmbeddingList() {
        var adapter = adapter(false, "{\"data\":[{\"embedding\":[-0.25,0.75]}]}", "openai");
        assertEquals(List.of(-0.25, 0.75), adapter.embed(TEXT));
    }

    @Test
    void arkRejectsAnOpenaiResponseOrInvalidCoordinates() {
        for (String response : List.of("{\"data\":[{\"embedding\":[1]}]}",
                "{\"data\":{\"embedding\":[\"0.5\"]}}", "{\"data\":{\"embedding\":[]}}")) {
            assertThrows(IllegalStateException.class, () -> adapter(true, response, "ark-multimodal").embed(TEXT));
        }
    }

    @Test
    void existingIndexRetainsItsIdentityAndArkUsesAnother() throws Exception {
        String oldKey = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("fixture\n" + BASE).getBytes(StandardCharsets.UTF_8)));
        assertEquals(oldKey, new EmbeddingUtils("unused", BASE, "fixture").compatibilityKey());
        assertEquals(oldKey, adapter(false, "", "openai").compatibilityKey());
        assertNotEquals(oldKey, adapter(true, "", "ark-multimodal").compatibilityKey());
        assertThrows(IllegalArgumentException.class, () -> adapter(false, "", "unknown"));
    }

    private EmbeddingUtils adapter(boolean ark, String response, String protocol) {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            assertEquals("POST", request.method());
            assertEquals(BASE + (ark ? "/embeddings/multimodal" : "/embeddings"), request.url().toString());
            assertEquals("Bearer fixture", request.header("Authorization"));
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            var body = JSON.parseObject(buffer.readUtf8());
            assertEquals("fixture", body.getString("model"));
            if (ark) {
                assertEquals("float", body.getString("encoding_format"));
                assertEquals(List.of(JSONObject.of("type", "text", "text", TEXT)), body.getJSONArray("input"));
            } else {
                assertEquals(TEXT, body.get("input"));
            }
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(response, MediaType.get("application/json"))).build();
        }).build();
        return new EmbeddingUtils("fixture", BASE + "/", "fixture", 0, 0, null, client, protocol);
    }
}
