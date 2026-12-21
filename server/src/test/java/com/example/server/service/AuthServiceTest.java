package com.example.server.service;

import com.example.server.mapper.UserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthServiceTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    private final UserMapper userMapper = mock(UserMapper.class);
    private AuthService authService;

    @BeforeEach
    void setup() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        authService = new AuthService(redisTemplate, userMapper);
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void recordLoginFailureUsesAtomicLuaScriptWithWindowSeconds() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of("auth:login-failures:alice")), eq("600")))
                .thenReturn(1L);

        authService.recordLoginFailure("alice");

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(), eq(List.of("auth:login-failures:alice")), eq("600"));
        RedisScript<?> script = scriptCaptor.getValue();
        assertEquals(Long.class, script.getResultType());
        assertTrue(script.getScriptAsString().contains("INCR"));
        assertTrue(script.getScriptAsString().contains("TTL"));
        assertTrue(script.getScriptAsString().contains("EXPIRE"));
        verify(valueOps, never()).increment(anyString());
        verify(redisTemplate, never()).expire(anyString(), anyLong(), any());
    }

    @Test
    void loginAttemptAllowedEnforcesFailureThresholdAndCleansCorruptedValue() {
        when(valueOps.get("auth:login-failures:alice")).thenReturn(null);
        assertTrue(authService.loginAttemptAllowed("alice"));

        when(valueOps.get("auth:login-failures:alice")).thenReturn("7");
        assertTrue(authService.loginAttemptAllowed("alice"));

        when(valueOps.get("auth:login-failures:alice")).thenReturn("8");
        assertFalse(authService.loginAttemptAllowed("alice"));

        when(valueOps.get("auth:login-failures:alice")).thenReturn("9");
        assertFalse(authService.loginAttemptAllowed("alice"));

        when(valueOps.get("auth:login-failures:alice")).thenReturn("not-a-number");
        assertTrue(authService.loginAttemptAllowed("alice"));
        verify(redisTemplate).delete("auth:login-failures:alice");
    }
}
