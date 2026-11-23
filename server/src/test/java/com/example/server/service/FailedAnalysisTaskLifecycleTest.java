package com.example.server.service;

import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class FailedAnalysisTaskLifecycleTest {
    @Test
    void replayOfDeletedMediaDoesNotDispatchOrChangeTheLedger() {
        FailedAnalysisTaskMapper mapper = mock(FailedAnalysisTaskMapper.class);
        FailedAnalysisTask record = new FailedAnalysisTask();
        record.setId(4L);
        record.setMediaId(7L);
        record.setAction(AnalysisTaskMsg.START_ANALYSIS);
        record.setStatus("FAILED");
        when(mapper.selectById(4L)).thenReturn(record);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.requireActive(7L)).thenThrow(new NoSuchElementException("deleted"));
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        TaskEventService events = mock(TaskEventService.class);
        FailedAnalysisTaskService service = new FailedAnalysisTaskService(mapper, mq, redis, events, lifecycle, mock(FixedMaterialStore.class), "analysis");

        assertThrows(NoSuchElementException.class, () -> service.replay(4L));

        verifyNoInteractions(mq, redis, events);
        verify(mapper, never()).updateById(record);
    }
}
