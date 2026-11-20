package com.example.server.service;

public interface MediaCleanupHandler {
    String kind();
    void clean(Long mediaId, String reference);
}
