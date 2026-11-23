package com.example.server.dto;

import java.util.ArrayList;
import java.util.List;

public class MediaCleanupManifest {
    public List<Item> items = new ArrayList<>();

    public static class Item {
        public String token;
        public MediaCleanupResource resource;
        public long leaseUntil;
        public boolean settled = true;
        public int attempts;
        public long nextAt;
        public boolean done;
        public String error;
        public String claim;
        public String attemptId;
        public String candidateState;
        public long attemptLeaseUntil;
    }
}
