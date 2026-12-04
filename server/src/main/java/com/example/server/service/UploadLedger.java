package com.example.server.service;

import lombok.Data;
import java.util.LinkedHashMap;
import java.util.Map;

@Data
public class UploadLedger {
    private Map<Integer, Part> parts = new LinkedHashMap<>();
    private Map<String, Operation> operations = new LinkedHashMap<>();
    private String mergeOperation;

    public record Part(String key, long length, String sha256, String operationId) { }

    @Data
    public static class Operation {
        private String id;
        private String key;
        private String kind;
        private Integer chunkIndex;
        private long leaseUntil;
        private long deadline;
        private boolean valid = true;
        private String writeState = "NOT_STARTED";
        private boolean adopted;
        private boolean cleanupDone;
        private int attempts;
        private long nextAttempt;
        private String claim;
        private long claimUntil;
        private String error;

        public boolean eligible(long now) {
            return valid && now < leaseUntil && now < deadline && claim == null;
        }
    }
}
