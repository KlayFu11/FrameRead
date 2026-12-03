package com.example.server.utils;

import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.util.UUID;

@Component
public class MinioUtils {

    private static final Logger log = LoggerFactory.getLogger(MinioUtils.class);

    private final MinioClient minioClient;
    private final MinioClient boundedMinioClient;
    private final MinioClient presignMinioClient;
    private final String bucketName;
    private final String endpoint;

    public MinioUtils(MinioClient minioClient,
                      MinioClient boundedMinioClient,
                      String bucketName,
                      String endpoint) {
        this(minioClient, boundedMinioClient, minioClient, bucketName, endpoint);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MinioUtils(@Qualifier("minioClient") MinioClient minioClient,
                      @Qualifier("boundedMinioClient") MinioClient boundedMinioClient,
                      @Qualifier("presignMinioClient") MinioClient presignMinioClient,
                      @Value("${minio.bucketName}") String bucketName,
                      @Value("${minio.endpoint}") String endpoint) {
        this.minioClient = minioClient;
        this.boundedMinioClient = boundedMinioClient;
        this.presignMinioClient = presignMinioClient == null ? minioClient : presignMinioClient;
        this.bucketName = bucketName;
        this.endpoint = endpoint.replaceAll("/+$", "");
    }

    public String uploadFile(MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("file is empty");
        String objectName = UUID.randomUUID() + fileSuffix(file.getOriginalFilename());
        String contentType = file.getContentType() == null
                ? "application/octet-stream"
                : file.getContentType();
        try (InputStream inputStream = file.getInputStream()) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName)
                    .object(objectName)
                    .stream(inputStream, file.getSize(), -1)
                    .contentType(contentType)
                    .build());
        }
        return objectUrl(objectName);
    }

    public String uploadLocalFile(File file) throws Exception {
        return uploadLocalFile(file, file.getName());
    }

    public String uploadLocalFile(File file, String originalFilename) throws Exception {
        return uploadLocalFile(file, originalFilename, "");
    }

    public String uploadLocalFile(File file, String originalFilename, String objectPrefix) throws Exception {
        if (file == null || !file.isFile()) throw new IllegalArgumentException("local file does not exist");
        String normalizedPrefix = objectPrefix == null || objectPrefix.isBlank()
                ? ""
                : objectPrefix.replaceAll("^/+|/+$", "") + "/";
        String objectName = normalizedPrefix + UUID.randomUUID() + fileSuffix(originalFilename);
        validateObjectName(objectName);
        String contentType = Files.probeContentType(file.toPath());
        if (contentType == null) contentType = "application/octet-stream";
        try (FileInputStream inputStream = new FileInputStream(file)) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName)
                    .object(objectName)
                    .stream(inputStream, file.length(), -1)
                    .contentType(contentType)
                    .build());
        }
        return objectUrl(objectName);
    }

    public String uploadObject(String objectName,
                               InputStream inputStream,
                               long size,
                               String contentType) throws Exception {
        validateObjectName(objectName);
        minioClient.putObject(PutObjectArgs.builder()
                .bucket(bucketName)
                .object(objectName)
                .stream(inputStream, size, -1)
                .contentType(contentType)
                .build());
        return objectUrl(objectName);
    }

    public String uploadLocalObject(File file, String objectName) throws Exception {
        if (file == null || !file.isFile()) throw new IllegalArgumentException("local file does not exist");
        validateObjectName(objectName);
        String contentType = Files.probeContentType(file.toPath());
        try (InputStream stream = new FileInputStream(file)) {
            boundedMinioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName).object(objectName)
                    .stream(stream, file.length(), -1)
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .build());
        }
        return objectUrl(objectName);
    }

    public void copyObjectTo(String objectName, OutputStream outputStream) {
        validateObjectName(objectName);
        try (GetObjectResponse inputStream = minioClient.getObject(GetObjectArgs.builder()
                .bucket(bucketName)
                .object(objectName)
                .build())) {
            inputStream.transferTo(outputStream);
        } catch (Exception e) {
            throw new IllegalStateException("MinIO 文件读取失败", e);
        }
    }

    /** 从受管 URL 读取对象，统一复用 URL/桶/对象名校验。 */
    public void copyManagedFileTo(String fileUrl, OutputStream outputStream) {
        if (!isManagedFile(fileUrl) || outputStream == null) {
            throw new IllegalArgumentException("invalid managed MinIO file");
        }
        copyObjectTo(objectName(fileUrl), outputStream);
    }

    /** 在受管来源与目标对象名之间复制；目标对象仍须由调用方登记生命周期并核对摘要。 */
    public void copyObject(String sourceUrl, String targetObjectName) {
        if (!isManagedFile(sourceUrl)) throw new IllegalArgumentException("invalid managed MinIO file");
        validateObjectName(targetObjectName);
        try {
            minioClient.copyObject(CopyObjectArgs.builder()
                    .bucket(bucketName)
                    .object(targetObjectName)
                    .source(CopySource.builder()
                            .bucket(bucketName)
                            .object(objectName(sourceUrl))
                            .build())
                    .build());
        } catch (Exception e) {
            throw new IllegalStateException("MinIO 文件复制失败", e);
        }
    }

    /** 判断对象复制失败是否由 MinIO 明确报告源对象不存在。 */
    public static boolean isMissingObjectFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ErrorResponseException response) {
                var error = response.errorResponse();
                String code = error == null ? null : error.code();
                if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) return true;
                continue;
            }
            // 仅兼容测试替身或未保留 MinIO 类型的适配层，不对任意模糊消息作推断。
            String message = current.getMessage();
            if ("NoSuchKey".equals(message) || "NoSuchObject".equals(message)) return true;
        }
        return false;
    }

    public void removeFile(String fileUrl) {
        if (fileUrl == null || fileUrl.isBlank()) return;
        if (!isManagedFile(fileUrl)) return;
        removeObject(objectName(fileUrl));
    }

    public void removeObject(String objectName) {
        validateObjectName(objectName);
        try {
            boundedMinioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucketName)
                    .object(objectName)
                    .build());
            log.info("minio_object_deleted object={}", objectName);
        } catch (Exception e) {
            throw new IllegalStateException("MinIO 文件删除失败", e);
        }
    }

    public boolean isManagedFile(String fileUrl) {
        return fileUrl != null && fileUrl.startsWith(endpoint + "/" + bucketName + "/");
    }

    public boolean isManagedFile(String fileUrl, String objectPrefix) {
        if (!isManagedFile(fileUrl)) return false;
        try {
            return objectName(fileUrl).startsWith(objectPrefix + "/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public boolean isEvidenceFrame(String fileUrl) {
        if (!isManagedFile(fileUrl) || fileUrl.contains("#")) return false;
        try {
            String name = objectName(fileUrl);
            return name.startsWith("evidence-frames/")
                    || name.matches("media/[0-9]+/evidence-frames/[^/]+");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public String readableSource(String source) {
        return presignSource(minioClient, source);
    }

    /** 为浏览器直连播放签发预签名地址；配置 minio.public-endpoint 时使用对外可访问地址。 */
    public String publicReadableSource(String source) {
        return presignSource(presignMinioClient, source);
    }

    private String presignSource(MinioClient client, String source) {
        if (source == null || !source.startsWith(endpoint + "/" + bucketName + "/")) return source;
        try {
            return client.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucketName)
                    .object(objectName(source))
                    .expiry(60 * 60)
                    .build());
        } catch (Exception e) {
            throw new IllegalStateException("MinIO 预签名地址生成失败", e);
        }
    }

    public String objectUrl(String objectName) {
        validateObjectName(objectName);
        return endpoint + "/" + bucketName + "/" + objectName;
    }

    private String objectName(String fileUrl) {
        String path = URI.create(fileUrl).getPath();
        String bucketPrefix = "/" + bucketName + "/";
        int start = path.indexOf(bucketPrefix);
        if (start < 0) throw new IllegalArgumentException("invalid MinIO object URL");
        String objectName = path.substring(start + bucketPrefix.length());
        validateObjectName(objectName);
        return objectName;
    }

    private void validateObjectName(String objectName) {
        if (objectName == null || objectName.isBlank()
                || objectName.startsWith("/") || objectName.contains("..")) {
            throw new IllegalArgumentException("invalid MinIO object name");
        }
    }

    private String fileSuffix(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || filename.length() - dot > 11) return "";
        String suffix = filename.substring(dot).toLowerCase();
        return suffix.matches("\\.[a-z0-9]+") ? suffix : "";
    }
}
