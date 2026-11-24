package com.example.server.service;

/** 对话历史读取或写入未获 Redis 确认。调用方按“暂不可用”或“未保存”处理，不得伪装成空历史。 */
public class ConversationUnavailableException extends RuntimeException {

    public ConversationUnavailableException(String reason, Throwable cause) {
        super(reason, cause);
    }
}
