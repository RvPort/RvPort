package cn.rvport.backend.artifact;

import java.nio.file.Path;

public interface ObjectStorageService {

    ObjectStoragePutResult put(String objectKey, String contentType, byte[] content);

    ObjectStoragePutResult putFile(String objectKey, String contentType, Path file);

    ObjectStorageObject get(String bucket, String objectKey);

    default java.io.InputStream open(String bucket, String objectKey) {
        return new java.io.ByteArrayInputStream(get(bucket, objectKey).content());
    }

    boolean exists(String bucket, String objectKey);

    void delete(String bucket, String objectKey);
}
