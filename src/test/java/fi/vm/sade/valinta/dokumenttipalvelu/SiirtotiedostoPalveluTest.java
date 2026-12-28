package fi.vm.sade.valinta.dokumenttipalvelu;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import fi.vm.sade.valinta.dokumenttipalvelu.dto.ObjectMetadata;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.OngoingStubbing;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.*;

public class SiirtotiedostoPalveluTest extends Testbase {
  private void mockSequenceForSave(
      int nbrOfRecoverablePutFailures, int nbrOfRecoverableGetAttributesFailures) {
    Testbase.RetryableException exception = new Testbase.RetryableException(SdkException.builder());

    OngoingStubbing<CompletableFuture<PutObjectResponse>> putCall =
        when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)));
    for (int retryCount = 0; retryCount < nbrOfRecoverablePutFailures; retryCount++) {
      putCall = putCall.thenThrow(exception);
    }
    putCall.thenReturn(completedFuture(PutObjectResponse.builder().build()));

    OngoingStubbing<CompletableFuture<GetObjectAttributesResponse>> getAttributesCall =
        when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)));
    for (int retryCount = 0; retryCount < nbrOfRecoverableGetAttributesFailures; retryCount++) {
      getAttributesCall = getAttributesCall.thenThrow(exception);
    }
    getAttributesCall.thenReturn(completedFuture(GetObjectAttributesResponse.builder().build()));

    when(client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenReturn(completedFuture(ListObjectsV2Response.builder().isTruncated(false).build()));
  }

  @Test
  public void testDocumentIdWithAdditionalInfo() throws IOException {
    mockSequenceForSave(0, 0);
    final ObjectMetadata metadata =
        siirtotiedostoPalvelu.saveSiirtotiedosto(
            "source",
            "sub",
            "someInfo",
            UUID.randomUUID().toString(),
            0,
            Files.newInputStream(Paths.get("src/test/resources/testfile.txt")),
            0);
    assertNotNull(metadata);
    assertTrue(metadata.documentId.startsWith("source_sub__"));
    assertTrue(metadata.documentId.contains("_someInfo_"));
  }

  @Test
  public void testFilesInSameExecutionUseExecutionStartTimeInKey() {
    mockSequenceForSave(0, 0);
    final long executionStartedAtEpochMillis = Instant.parse("2026-12-08T08:15:30Z").toEpochMilli();
    final byte[] data = "[]".getBytes(UTF_8);

    final ObjectMetadata firstFile =
        siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
            "source",
            "sub",
            "",
            "execution",
            1,
            new ByteArrayInputStream(data),
            0,
            executionStartedAtEpochMillis);
    final ObjectMetadata secondFile =
        siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
            "source",
            "sub",
            "",
            "execution",
            2,
            new ByteArrayInputStream(data),
            0,
            executionStartedAtEpochMillis);

    assertEquals("source/source_sub__2026-12-08_10.15.30+0200__execution_1.json", firstFile.key);
    assertEquals("source/source_sub__2026-12-08_10.15.30+0200__execution_2.json", secondFile.key);
  }

  @Test
  public void testIfNoneMatchAppliesOnlyToSaveWithExecutionStartTime() {
    mockSequenceForSave(0, 0);
    final byte[] data = "[]".getBytes(UTF_8);

    siirtotiedostoPalvelu.saveSiirtotiedosto(
        "source", "sub", "", "old", 1, new ByteArrayInputStream(data), 0);
    siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
        "source", "sub", "", "new", 1, new ByteArrayInputStream(data), 0, 0L);

    ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
    verify(client, times(2)).putObject(requests.capture(), any(AsyncRequestBody.class));
    assertNull(requests.getAllValues().get(0).ifNoneMatch());
    assertNull(requests.getAllValues().get(0).checksumAlgorithm());
    assertEquals("*", requests.getAllValues().get(1).ifNoneMatch());
    assertEquals(ChecksumAlgorithm.SHA256, requests.getAllValues().get(1).checksumAlgorithm());
    assertFalse(requests.getAllValues().get(1).metadata().containsKey("content-sha256"));
  }

  @Test
  public void testConditionalWriteRetriesAfterConflict() {
    mockSequenceForSave(0, 0);
    CompletableFuture<PutObjectResponse> conflict = new CompletableFuture<>();
    conflict.completeExceptionally(S3Exception.builder().statusCode(409).build());
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(conflict, completedFuture(PutObjectResponse.builder().build()));

    assertNotNull(
        siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
            "source",
            "sub",
            "",
            "execution",
            1,
            new ByteArrayInputStream("[]".getBytes(UTF_8)),
            1,
            0L));
    verify(client, times(2)).putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class));
  }

  @Test
  public void testConditionalWriteRetriesWhenObjectDisappearsBeforeChecksumRead() {
    CompletableFuture<PutObjectResponse> alreadyExists = new CompletableFuture<>();
    alreadyExists.completeExceptionally(S3Exception.builder().statusCode(412).build());
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(alreadyExists, completedFuture(PutObjectResponse.builder().build()));
    CompletableFuture<GetObjectAttributesResponse> missingObject = new CompletableFuture<>();
    missingObject.completeExceptionally(S3Exception.builder().statusCode(404).build());
    when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)))
        .thenReturn(missingObject, completedFuture(GetObjectAttributesResponse.builder().build()));

    ObjectMetadata metadata =
        siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
            "source", "sub", "", "execution", 1, new ByteArrayInputStream("[]".getBytes(UTF_8)), 1, 0L);

    ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
    verify(client, times(2)).putObject(requests.capture(), any(AsyncRequestBody.class));
    for (PutObjectRequest request : requests.getAllValues()) {
      assertEquals(metadata.key, request.key());
      assertEquals("*", request.ifNoneMatch());
    }
  }

  @Test
  public void testConditionalWriteAcceptsSameContentAfterPreconditionFailure() {
    byte[] content = "[]".getBytes(UTF_8);
    CompletableFuture<PutObjectResponse> preconditionFailed = new CompletableFuture<>();
    preconditionFailed.completeExceptionally(S3Exception.builder().statusCode(412).build());
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(preconditionFailed);
    when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)))
        .thenReturn(
            completedFuture(
                GetObjectAttributesResponse.builder()
                    .checksum(Checksum.builder().checksumSHA256(sha256(content)).build())
                    .build()));

    ObjectMetadata metadata =
        siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
            "source", "sub", "", "execution", 1, new ByteArrayInputStream(content), 0, 0L);
    assertNotNull(metadata);
    ArgumentCaptor<GetObjectAttributesRequest> request =
        ArgumentCaptor.forClass(GetObjectAttributesRequest.class);
    verify(client).getObjectAttributes(request.capture());
    assertTrue(request.getValue().objectAttributes().contains(ObjectAttributes.CHECKSUM));
  }

  @Test
  public void testConditionalWriteRejectsDifferentContentAfterPreconditionFailure() {
    mockSequenceForSave(0, 0);
    CompletableFuture<PutObjectResponse> preconditionFailed = new CompletableFuture<>();
    preconditionFailed.completeExceptionally(S3Exception.builder().statusCode(412).build());
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(preconditionFailed);
    when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)))
        .thenReturn(
            completedFuture(
                GetObjectAttributesResponse.builder()
                    .checksum(Checksum.builder().checksumSHA256("different").build())
                    .build()));

    assertThrows(
        DocumentIdAlreadyExistsException.class,
        () ->
            siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
                "source",
                "sub",
                "",
                "execution",
                1,
                new ByteArrayInputStream("[]".getBytes(UTF_8)),
                0,
                0L));
  }

  @Test
  public void testConditionalWriteRejectsObjectWithoutSha256Checksum() {
    CompletableFuture<PutObjectResponse> preconditionFailed = new CompletableFuture<>();
    preconditionFailed.completeExceptionally(S3Exception.builder().statusCode(412).build());
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(preconditionFailed);
    when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)))
        .thenReturn(completedFuture(GetObjectAttributesResponse.builder().build()));

    assertThrows(
        DocumentIdAlreadyExistsException.class,
        () ->
            siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
                "source",
                "sub",
                "",
                "execution",
                1,
                new ByteArrayInputStream("[]".getBytes(UTF_8)),
                0,
                0L));
  }

  @Test
  public void testConditionalWriteRetriesAttributeFailure() {
    byte[] content = "[]".getBytes(UTF_8);
    CompletableFuture<PutObjectResponse> preconditionFailed = new CompletableFuture<>();
    preconditionFailed.completeExceptionally(S3Exception.builder().statusCode(412).build());
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(preconditionFailed);
    CompletableFuture<GetObjectAttributesResponse> attributeFailure = new CompletableFuture<>();
    attributeFailure.completeExceptionally(new Testbase.RetryableException(SdkException.builder()));
    when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)))
        .thenReturn(
            attributeFailure,
            completedFuture(
                GetObjectAttributesResponse.builder()
                    .checksum(Checksum.builder().checksumSHA256(sha256(content)).build())
                    .build()));

    assertNotNull(
        siirtotiedostoPalvelu.saveUniqueSiirtotiedosto(
            "source", "sub", "", "execution", 1, new ByteArrayInputStream(content), 1, 0L));
    verify(client, times(2)).getObjectAttributes(any(GetObjectAttributesRequest.class));
  }

  private static String sha256(byte[] content) {
    try {
      return Base64.getEncoder()
          .encodeToString(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  public void testSaveSucceedsAfterRetry() throws IOException {
    mockSequenceForSave(2, 2);
    final ObjectMetadata metadata =
        siirtotiedostoPalvelu.saveSiirtotiedosto(
            "source",
            "sub",
            "",
            UUID.randomUUID().toString(),
            0,
            Files.newInputStream(Paths.get("src/test/resources/testfile.txt")),
            3);
    assertNotNull(metadata);
    assertTrue(metadata.documentId.startsWith("source_sub__"));
  }

  @Test
  public void testSaveFailsAfterPutObjectRetries() throws IOException {
    mockSequenceForSave(3, 0);
    try {
      siirtotiedostoPalvelu.saveSiirtotiedosto(
          "source",
          "sub",
          "",
          UUID.randomUUID().toString(),
          0,
          Files.newInputStream(Paths.get("src/test/resources/testfile.txt")),
          2);
      fail("Expected exception not thrown");
    } catch (RuntimeException ignored) {
    }
  }

  @Test
  public void testSaveFailsAfterGetAttributesRetries() throws IOException {
    mockSequenceForSave(0, 4);
    try {
      siirtotiedostoPalvelu.saveSiirtotiedosto(
          "source",
          "sub",
          "",
          UUID.randomUUID().toString(),
          0,
          Files.newInputStream(Paths.get("src/test/resources/testfile.txt")),
          3);
      fail("Expected exception not thrown");
    } catch (RuntimeException ignored) {
    }
  }

  @Test
  public void testSaveFailsWhenNonRetryableError() throws IOException {
    when(client.putObject(any(PutObjectRequest.class), any(AsyncRequestBody.class)))
        .thenReturn(completedFuture(PutObjectResponse.builder().build()));
    when(client.getObjectAttributes(any(GetObjectAttributesRequest.class)))
        .thenThrow(new RuntimeException());
    when(client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenReturn(completedFuture(ListObjectsV2Response.builder().isTruncated(false).build()));
    try {
      siirtotiedostoPalvelu.saveSiirtotiedosto(
          "source",
          "sub",
          "",
          UUID.randomUUID().toString(),
          0,
          Files.newInputStream(Paths.get("src/test/resources/testfile.txt")),
          2);
      fail("Expected exception not thrown");
    } catch (RuntimeException ignored) {
    }
  }
}
