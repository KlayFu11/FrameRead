package com.example.server.dto;

/** 一条已归属到某次报告完成的问答记录。{@code at} 是服务器写入时间（epoch millis）。 */
public record ConversationTurn(String question, String answer, String completionId, long at) {

    public ConversationTurn {
        question = question == null ? "" : question;
        answer = answer == null ? "" : answer;
        completionId = completionId == null ? "" : completionId;
    }
}
