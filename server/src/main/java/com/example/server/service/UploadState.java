package com.example.server.service;

final class UploadState {
    private UploadState() { }

    static void advance(UploadSessionStore.Session session, long now) {
        for (UploadLedger.Operation operation : session.ledger.getOperations().values()) {
            if (operation.isValid() && !operation.eligible(now)) operation.setValid(false);
        }
        if ("MERGING".equals(session.state)) {
            UploadLedger.Operation merge = session.ledger.getOperations().get(session.ledger.getMergeOperation());
            if (merge == null || !merge.eligible(now)) {
                session.state = "RECEIVING";
                session.ledger.setMergeOperation(null);
            }
        }
        if ("RECEIVING".equals(session.state) && session.expiresAt <= now &&
                session.ledger.getOperations().values().stream().noneMatch(op -> op.eligible(now))) session.state = "CLOSED";
    }

    static boolean referenced(UploadSessionStore.Session session, UploadLedger.Operation operation) {
        return session.ledger.getParts().values().stream().anyMatch(part -> operation.getId().equals(part.operationId()));
    }
}
