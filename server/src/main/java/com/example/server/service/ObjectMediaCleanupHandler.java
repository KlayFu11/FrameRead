package com.example.server.service;

import com.example.server.utils.MinioUtils;
import org.springframework.stereotype.Component;

@Component
public class ObjectMediaCleanupHandler implements MediaCleanupHandler {
    private final MinioUtils minio;

    public ObjectMediaCleanupHandler(MinioUtils minio) {
        this.minio = minio;
    }

    @Override
    public String kind() { return "OBJECT"; }

    @Override
    public void clean(Long mediaId, String reference) {
        if (!minio.isManagedFile(reference)) throw new IllegalArgumentException("清理引用不是本实例的对象");
        minio.removeFile(reference);
    }
}
