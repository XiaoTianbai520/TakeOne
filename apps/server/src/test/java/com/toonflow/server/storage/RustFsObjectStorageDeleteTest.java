package com.toonflow.server.storage;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.S3Error;

/** #45 对象批量删除必须逐键检查错误，部分失败不能报告成功。 */
class RustFsObjectStorageDeleteTest {

    @Test
    void emptyDeleteErrorsAreAccepted() {
        DeleteObjectsResponse response = DeleteObjectsResponse.builder().build();
        assertThatCode(() -> RustFsObjectStorage.verifyDeleteResponse(response)).doesNotThrowAnyException();
    }

    @Test
    void perKeyDeleteErrorFailsTheBatch() {
        DeleteObjectsResponse response = DeleteObjectsResponse.builder()
                .errors(S3Error.builder().key("assets/projects/1/a/v1/original").code("AccessDenied")
                        .message("denied").build())
                .build();
        assertThatThrownBy(() -> RustFsObjectStorage.verifyDeleteResponse(response))
                .isInstanceOfSatisfying(StorageExceptions.StorageUnavailableException.class,
                        exception -> assertThat(exception.code()).isEqualTo("STORAGE_PARTIAL_DELETE"));
    }
}
