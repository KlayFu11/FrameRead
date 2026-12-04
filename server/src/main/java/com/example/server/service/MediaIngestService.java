package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.utils.MinioUtils;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
public class MediaIngestService {

    private final MinioUtils minioUtils;
    private final UrlImportService urlImports;
    private final MediaService mediaService;

    public MediaIngestService(MinioUtils minioUtils,
                              UrlImportService urlImports,
                              MediaService mediaService) {
        this.minioUtils = minioUtils;
        this.urlImports = urlImports;
        this.mediaService = mediaService;
    }

    public MediaFile ingestFile(MultipartFile file, Long userId) throws Exception {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("上传文件不能为空");

        String filename = mediaService.normalizeVideoFilename(file.getOriginalFilename());
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        try (InputStream input = file.getInputStream()) {
            byte[] buffer = new byte[65_536];
            for (int size; (size = input.read(buffer)) != -1;) {
                md5.update(buffer, 0, size); sha256.update(buffer, 0, size);
            }
        }
        String fileUrl = minioUtils.uploadFile(file);
        return mediaService.saveUploadedMedia(filename, fileUrl, userId,
                HexFormat.of().formatHex(md5.digest()), HexFormat.of().formatHex(sha256.digest()));
    }

    public MediaFile ingestUrl(String url, Long userId) throws Exception {
        return urlImports.ingest(url, userId);
    }
}
