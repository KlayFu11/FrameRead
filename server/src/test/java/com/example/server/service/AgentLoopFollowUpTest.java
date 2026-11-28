package com.example.server.service;

import com.example.server.dto.ConversationTurn;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.utils.DeepSeekUtils;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentLoopFollowUpTest {

    private final DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
    private final AgentLoopService service = new AgentLoopService(deepSeek,
            mock(LongVideoContextService.class), mock(AgentCheckpointService.class),
            mock(AgentTelemetry.class), mock(EvidenceVerificationService.class),
            mock(TaskEventService.class), mock(MediaLifecycleService.class),
            mock(AnalysisWorkService.class), 2, 60_000, 50_000, 0);

    @Test
    void followUpAnswerUsesVerifiedEvidenceAndLabelsOffVideoKnowledge() {
        when(deepSeek.answer(eq("FOLLOW_UP"), anyString(), anyString())).thenReturn("回答");
        VideoContext context = new VideoContext("video", "总结目标", List.of());
        VideoEvidenceHit hit = new VideoEvidenceHit(61_000, 75_000, "PLATFORM_SUBTITLE",
                "字幕片段", "实际平台字幕", List.of("画面文字"), "CUE", List.of(), "cue-1");

        String answer = service.answerFollowUp(context, "## 正式报告\n正文",
                List.of(new ConversationTurn("上一问", "上一答", "report-1", 1L)), List.of(hit), "讲了什么？");

        assertEquals("回答", answer);
        verify(deepSeek).answer(eq("FOLLOW_UP"), contains("片外补充"), argThat(prompt ->
                prompt.contains("总结目标")
                        && prompt.contains("## 正式报告")
                        && prompt.contains("上一问")
                        && prompt.contains("[01:01-01:15]")
                        && prompt.contains("PLATFORM_SUBTITLE")
                        && prompt.contains("CUE")
                        && prompt.contains("实际平台字幕")
                        && !prompt.contains("语音：实际平台字幕")
                        && prompt.contains("画面文字")
                        && prompt.contains("当前追问：讲了什么？")));
    }

    @Test
    void emptyEvidenceIsStatedInsteadOfInvented() {
        when(deepSeek.answer(eq("FOLLOW_UP"), anyString(), anyString())).thenReturn("证据不足");
        VideoContext context = new VideoContext("video", "目标", List.of());

        service.answerFollowUp(context, null, List.of(), List.of(), "问题");

        verify(deepSeek).answer(eq("FOLLOW_UP"), anyString(),
                contains("未检索到与问题直接相关的视频证据"));
    }
}
