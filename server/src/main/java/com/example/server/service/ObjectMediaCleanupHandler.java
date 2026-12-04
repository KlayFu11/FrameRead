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

    public void confirmAbsent(String reference) {
        if (!minio.isManagedFile(reference)) throw new IllegalArgumentException("清理引用不是本实例的对象");
        try {
            // 有任意字节即可证实对象仍存在，不把大对象下载到内存。
            minio.copyManagedFileTo(reference, new java.io.OutputStream() {
                @Override public void write(int value) throws java.io.IOException {
                    throw new java.io.IOException("OBJECT_STILL_PRESENT");
                }
            });
        } catch (RuntimeException error) {
            Throwable cause = error;
            while (cause != null) {
                if (cause instanceof io.minio.errors.ErrorResponseException response
                        && "NoSuchKey".equals(response.errorResponse().code())) return;
                if (cause.getCause() == cause) break;
                cause = cause.getCause();
            }
            throw new IllegalStateException("OBJECT_DELETION_UNCONFIRMED", error);
        }
        throw new IllegalStateException("OBJECT_STILL_PRESENT");
    }
}
