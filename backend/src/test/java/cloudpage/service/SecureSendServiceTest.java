package cloudpage.service;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import cloudpage.dto.CreatedSecureSend;
import cloudpage.exceptions.InvalidSecureSendPasswordException;
import cloudpage.exceptions.ResourceAlreadyExistsException;
import cloudpage.exceptions.ResourceConflictException;
import cloudpage.exceptions.ResourceNotFoundException;
import cloudpage.exceptions.SecureSendUnavailableException;
import cloudpage.exceptions.ShareAccessDeniedException;
import cloudpage.model.GuestPermission;
import cloudpage.model.SecureSend;
import cloudpage.model.SecureSendEvent;
import cloudpage.model.SecureSendMode;
import cloudpage.model.SharedResourceType;
import cloudpage.model.User;
import cloudpage.repository.SecureSendEventRepository;
import cloudpage.repository.SecureSendRepository;
import cloudpage.repository.UserRepository;
import cloudpage.util.FileUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@ExtendWith(MockitoExtension.class)
class SecureSendServiceTest {

  private static final Instant NOW = Instant.parse("2026-07-17T10:00:00Z");

  @Mock private SecureSendRepository secureSendRepository;
  @Mock private UserRepository userRepository;
  @Mock private SecureSendEventRepository eventRepository;
  @Mock private TrashService trashService;

  @TempDir Path tempDir;

  private SecureSendService service;
  private User owner;

  @BeforeEach
  void setUp() {
    service =
        new SecureSendService(
            secureSendRepository,
            userRepository,
            new FolderService(),
            new FileService(),
            new BCryptPasswordEncoder(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            eventRepository,
            mock(ResourceMoveService.class),
            trashService);
    owner = new User();
    owner.setId("owner-1");
    owner.setRootFolderPath(tempDir.toString());
    lenient()
        .when(secureSendRepository.save(any(SecureSend.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
  }

  @Test
  void createStoresOnlyHashedTokenAndPassword() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");

    CreatedSecureSend created =
        service.create(owner, "report.pdf", NOW.plusSeconds(3600), "secret");

    SecureSend send = created.secureSend();
    assertEquals("owner-1", send.getOwnerId());
    assertEquals("report.pdf", send.getRelativeFilePath());
    assertEquals("report.pdf", send.getDisplayName());
    assertNotEquals(created.token(), send.getTokenHash());
    assertEquals(64, send.getTokenHash().length());
    assertNotEquals("secret", send.getPasswordHash());
    assertTrue(new BCryptPasswordEncoder().matches("secret", send.getPasswordHash()));
  }

  @Test
  void resolveReturnsOnlyPinnedTargetFile() throws Exception {
    Path target = Files.writeString(tempDir.resolve("target.txt"), "allowed");
    Files.writeString(tempDir.resolve("other.txt"), "private");
    CreatedSecureSend created = service.create(owner, "target.txt", NOW.plusSeconds(3600), null);
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    var resolved = service.resolve(created.token(), null, "");

    assertEquals(target.toRealPath(), resolved.getPath());
    assertTrue(resolved.getFileResource().getResource().exists());
  }

  @Test
  void passwordProtectedLinkRejectsMissingAndWrongPasswords() throws Exception {
    Files.writeString(tempDir.resolve("secret.txt"), "data");
    CreatedSecureSend created =
        service.create(owner, "secret.txt", NOW.plusSeconds(3600), "correct");
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));

    assertThrows(
        InvalidSecureSendPasswordException.class, () -> service.resolve(created.token(), null, ""));
    assertThrows(
        InvalidSecureSendPasswordException.class,
        () -> service.resolve(created.token(), "wrong", ""));
  }

  @Test
  void expiredAndRevokedLinksAreUnavailable() throws Exception {
    Files.writeString(tempDir.resolve("doc.txt"), "data");
    CreatedSecureSend expired = service.create(owner, "doc.txt", NOW.plusSeconds(1), null);
    expired.secureSend().setExpiresAt(NOW);
    when(secureSendRepository.findByTokenHash(expired.secureSend().getTokenHash()))
        .thenReturn(Optional.of(expired.secureSend()));
    assertThrows(
        SecureSendUnavailableException.class, () -> service.resolve(expired.token(), null, ""));

    CreatedSecureSend revoked = service.create(owner, "doc.txt", NOW.plusSeconds(60), null);
    revoked.secureSend().setRevokedAt(NOW);
    when(secureSendRepository.findByTokenHash(revoked.secureSend().getTokenHash()))
        .thenReturn(Optional.of(revoked.secureSend()));
    assertThrows(
        SecureSendUnavailableException.class, () -> service.resolve(revoked.token(), null, ""));
  }

  @Test
  void revokeIsScopedToOwnerAndTakesEffectImmediately() {
    SecureSend send = new SecureSend();
    send.setId("send-1");
    when(secureSendRepository.lockByIdAndOwnerId("send-1", "owner-1"))
        .thenReturn(Optional.of(send));

    service.revoke("owner-1", "send-1");

    assertEquals(NOW, send.getRevokedAt());
    verify(secureSendRepository).save(send);
    assertFalse(service.list("different-owner").stream().findAny().isPresent());
  }

  @Test
  void reactivationRestoresTheSamePasswordProtectedLinkWithoutChangingItsSettings()
      throws Exception {
    Path target = Files.writeString(tempDir.resolve("report.pdf"), "report");
    CreatedSecureSend created = service.create(owner, "report.pdf", null, "secret");
    SecureSend send = created.secureSend();
    String tokenHash = send.getTokenHash();
    String passwordHash = send.getPasswordHash();
    send.setLastAccessedAt(NOW.minusSeconds(60));
    when(secureSendRepository.lockByIdAndOwnerId(send.getId(), "owner-1"))
        .thenReturn(Optional.of(send));
    when(secureSendRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(send));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    service.revoke("owner-1", send.getId());
    assertThrows(
        SecureSendUnavailableException.class, () -> service.resolve(created.token(), "secret", ""));

    clearInvocations(secureSendRepository);
    service.reactivate("owner-1", send.getId());

    verify(secureSendRepository).save(send);
    assertNull(send.getRevokedAt());
    assertEquals(tokenHash, send.getTokenHash());
    assertEquals(passwordHash, send.getPasswordHash());
    assertNull(send.getExpiresAt());
    assertEquals("report.pdf", send.getRelativeFilePath());
    assertEquals(NOW.minusSeconds(60), send.getLastAccessedAt());
    assertThrows(
        InvalidSecureSendPasswordException.class,
        () -> service.resolve(created.token(), "wrong", ""));
    assertEquals(target.toRealPath(), service.resolve(created.token(), "secret", "").getPath());
  }

  @Test
  void reactivationRejectsExpiredLinksWithoutChangingRevocation() {
    SecureSend send = new SecureSend();
    send.setId("expired");
    send.setRevokedAt(NOW.minusSeconds(60));
    send.setExpiresAt(NOW);
    when(secureSendRepository.lockByIdAndOwnerId("expired", "owner-1"))
        .thenReturn(Optional.of(send));

    assertThrows(IllegalArgumentException.class, () -> service.reactivate("owner-1", "expired"));

    assertNotNull(send.getRevokedAt());
    verify(secureSendRepository, never()).save(send);
  }

  @Test
  void reactivationRejectsDeletedAndOtherOwnersLinks() {
    assertThrows(ResourceNotFoundException.class, () -> service.reactivate("owner-1", "missing"));
    verify(secureSendRepository).lockByIdAndOwnerId("missing", "owner-1");
    verify(secureSendRepository, never()).save(any());
  }

  @Test
  void reactivationRejectsAnAlreadyActiveLink() {
    SecureSend send = new SecureSend();
    send.setId("active");
    when(secureSendRepository.lockByIdAndOwnerId("active", "owner-1"))
        .thenReturn(Optional.of(send));

    assertThrows(IllegalArgumentException.class, () -> service.reactivate("owner-1", "active"));
    verify(secureSendRepository, never()).save(send);
  }

  @Test
  void folderLinkListsItsContentsAndNavigatesIntoSubfolders() throws Exception {
    Path project = Files.createDirectory(tempDir.resolve("project"));
    Files.writeString(project.resolve("readme.md"), "readme");
    Path images = Files.createDirectory(project.resolve("images"));
    Files.writeString(images.resolve("photo.jpg"), "jpeg-bytes");
    Files.writeString(tempDir.resolve("private.txt"), "private");
    CreatedSecureSend created = service.create(owner, "project", NOW.plusSeconds(3600), null);
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    assertEquals(SharedResourceType.FOLDER, created.secureSend().getResourceType());
    assertEquals(
        SharedResourceType.FOLDER,
        service.describe(created.token()).resourceType(),
        "the landing page needs to know it is browsing a folder");

    var top = service.listFolder(created.token(), null, "");
    assertEquals(List.of("images", "readme.md"), top.stream().map(item -> item.getName()).toList());
    assertTrue(top.get(0).isDirectory());
    assertEquals("images", top.get(0).getPath());

    var nested = service.listFolder(created.token(), null, "images");
    assertEquals(1, nested.size());
    // Paths stay relative to the share so the recipient can pass them straight back.
    assertEquals("images/photo.jpg", nested.get(0).getPath());
    assertEquals(
        images.resolve("photo.jpg").toRealPath(),
        service.resolve(created.token(), null, "images/photo.jpg").getPath());
  }

  @Test
  void folderLinkConfinesEveryPathToTheSharedFolder() throws Exception {
    Path project = Files.createDirectory(tempDir.resolve("project"));
    Files.writeString(project.resolve("inside.txt"), "inside");
    Files.writeString(tempDir.resolve("private.txt"), "private");
    CreatedSecureSend created = service.create(owner, "project", NOW.plusSeconds(3600), null);
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    for (String escaping :
        List.of("../private.txt", "../", "/etc/passwd", "images/../../private.txt")) {
      assertThrows(
          SecureSendUnavailableException.class,
          () -> service.resolve(created.token(), null, escaping),
          escaping + " must not resolve through a folder link");
    }
    // The archive endpoint is confined the same way.
    assertThrows(
        SecureSendUnavailableException.class,
        () -> service.resolveFolderArchive(created.token(), null, ".."));
    assertEquals(
        project.toRealPath(), service.resolveFolderArchive(created.token(), null, "").folder());
  }

  @Test
  void folderLinkStillHonoursThePasswordOnEveryOperation() throws Exception {
    Path project = Files.createDirectory(tempDir.resolve("project"));
    Files.writeString(project.resolve("inside.txt"), "inside");
    CreatedSecureSend created = service.create(owner, "project", NOW.plusSeconds(3600), "correct");
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));

    assertThrows(
        InvalidSecureSendPasswordException.class,
        () -> service.listFolder(created.token(), null, ""));
    assertThrows(
        InvalidSecureSendPasswordException.class,
        () -> service.resolve(created.token(), "wrong", "inside.txt"));
    assertThrows(
        InvalidSecureSendPasswordException.class,
        () -> service.resolveFolderArchive(created.token(), "wrong", ""));

    // Describing the link needs no password; it is what the landing page shows first.
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));
    assertTrue(service.describe(created.token()).passwordProtected());
  }

  @Test
  void fileLinkAcceptsNoChildPathAndTheTrashCannotBeShared() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");
    Path trash = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Files.writeString(trash.resolve("deleted.txt"), "deleted");
    CreatedSecureSend created = service.create(owner, "report.pdf", NOW.plusSeconds(3600), null);
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    assertEquals(SharedResourceType.FILE, created.secureSend().getResourceType());
    assertThrows(
        SecureSendUnavailableException.class,
        () -> service.resolve(created.token(), null, "anything.txt"));
    assertThrows(
        SecureSendUnavailableException.class, () -> service.listFolder(created.token(), null, ""));
    assertThrows(
        RuntimeException.class,
        () -> service.create(owner, FileUtils.TRASH_DIR, NOW.plusSeconds(60), null));
  }

  @Test
  void creationRejectsPathsOutsideOwnerRoot() throws Exception {
    Path outside = Files.createTempFile("outside-secure-send", ".txt");
    try {
      assertThrows(
          RuntimeException.class,
          () -> service.create(owner, outside.toString(), NOW.plusSeconds(60), null));
    } finally {
      Files.deleteIfExists(outside);
    }
  }

  @Test
  void createWithNullExpirySucceeds() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");

    CreatedSecureSend created = service.create(owner, "report.pdf", null, null);

    assertThat(created.secureSend().getExpiresAt()).isNull();
  }

  @Test
  void createRejectsExpiryTooFarInFuture() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");
    Instant tooFar = NOW.plus(Duration.ofDays(31));

    assertThrows(
        IllegalArgumentException.class, () -> service.create(owner, "report.pdf", tooFar, null));
  }

  @Test
  void nullExpiryLinkNeverExpires() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");
    CreatedSecureSend created = service.create(owner, "report.pdf", null, null);
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    assertDoesNotThrow(() -> service.describe(created.token()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void bindingRejectsAReplacementAtTheOriginalPath(boolean directory) throws Exception {
    Path target = tempDir.resolve("shared");
    if (directory) {
      Files.createDirectory(target);
    } else {
      Files.writeString(target, "original");
    }
    CreatedSecureSend created = service.create(owner, "shared", NOW.plusSeconds(60), null);
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));
    assertDoesNotThrow(() -> service.describe(created.token()));

    Files.move(target, tempDir.resolve("original"));
    if (directory) {
      Files.createDirectory(target);
    } else {
      Files.writeString(target, "replacement");
    }
    assertThrows(SecureSendUnavailableException.class, () -> service.describe(created.token()));
  }

  @Test
  void legacyLinkNeedsToBeRecreated() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");
    CreatedSecureSend created = service.create(owner, "report.pdf", NOW.plusSeconds(60), null);
    SecureSend send = created.secureSend();
    send.setResourceIdentity(null);
    when(secureSendRepository.findByTokenHash(send.getTokenHash())).thenReturn(Optional.of(send));

    assertTrue(service.toDto(send, null).isRequiresNewLink());
    assertThrows(SecureSendUnavailableException.class, () -> service.describe(created.token()));
  }

  @Test
  void deleteRemovesRecordEntirely() {
    SecureSend send = new SecureSend();
    send.setId("send-1");
    send.setOwnerId("owner-1");
    when(secureSendRepository.lockByIdAndOwnerId("send-1", "owner-1"))
        .thenReturn(Optional.of(send));

    service.delete("owner-1", "send-1");

    verify(secureSendRepository).delete(send);
  }

  @Test
  void deleteUnknownIdThrowsResourceNotFound() {
    when(secureSendRepository.lockByIdAndOwnerId("missing", "owner-1"))
        .thenReturn(Optional.empty());

    assertThrows(ResourceNotFoundException.class, () -> service.delete("owner-1", "missing"));
  }

  @Test
  void resolveSetsLastAccessedAt() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");
    CreatedSecureSend created = service.create(owner, "report.pdf", NOW.plusSeconds(3600), null);
    assertNull(created.secureSend().getLastAccessedAt());
    when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));

    service.resolve(created.token(), null, "");

    verify(secureSendRepository).recordAccess(created.secureSend().getId(), NOW);
  }

  // --- guest permissions -----------------------------------------------------

  private CreatedSecureSend folderLink(SecureSendMode mode, String password) throws Exception {
    Path project = Files.createDirectories(tempDir.resolve("project"));
    Files.writeString(project.resolve("notes.txt"), "notes");
    Files.writeString(project.resolve("data.bin"), "binary");
    CreatedSecureSend created =
        service.create(owner, "project", NOW.plusSeconds(3600), password, mode);
    lenient()
        .when(secureSendRepository.findByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    lenient()
        .when(secureSendRepository.lockByTokenHash(created.secureSend().getTokenHash()))
        .thenReturn(Optional.of(created.secureSend()));
    lenient().when(userRepository.findById("owner-1")).thenReturn(Optional.of(owner));
    return created;
  }

  @Test
  void customGuestPermissionsAreOnlyOfferedForFolders() throws Exception {
    Files.writeString(tempDir.resolve("report.pdf"), "report");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.create(
                owner, "report.pdf", NOW.plusSeconds(3600), null, SecureSendMode.VIEW_ONLY));
    assertEquals(
        SecureSendMode.READ_ONLY,
        service
            .create(owner, "report.pdf", NOW.plusSeconds(3600), null, SecureSendMode.READ_ONLY)
            .secureSend()
            .modeOrDefault());
  }

  @Test
  void uploadLinksMustExpire() throws Exception {
    Files.createDirectory(tempDir.resolve("inbox"));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.create(owner, "inbox", null, null, SecureSendMode.UPLOAD_ONLY));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.create(owner, "inbox", null, null, SecureSendMode.CONTRIBUTE));
  }

  @Test
  void legacyLinksWithoutAModeKeepViewAndDownload() throws Exception {
    CreatedSecureSend created = folderLink(null, null);

    assertNull(created.secureSend().getMode());
    assertEquals(SecureSendMode.READ_ONLY, created.secureSend().modeOrDefault());
    assertEquals(2, service.listFolder(created.token(), null, "").size());
    assertNotNull(service.resolve(created.token(), null, "data.bin"));
  }

  @Test
  void viewOnlyLinksPreviewButNeverDownload() throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.VIEW_ONLY, null);

    assertEquals(2, service.listFolder(created.token(), null, "").size());
    assertNotNull(service.preview(created.token(), null, "notes.txt"));
    assertThrows(
        ShareAccessDeniedException.class,
        () -> service.resolve(created.token(), null, "notes.txt"));
    assertThrows(
        ShareAccessDeniedException.class,
        () -> service.resolveFolderArchive(created.token(), null, ""));
    // A preview of something the browser cannot show inline would just be a download.
    assertThrows(
        ShareAccessDeniedException.class, () -> service.preview(created.token(), null, "data.bin"));
  }

  @Test
  void uploadOnlyLinksHideTheFolder() throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.UPLOAD_ONLY, null);

    assertThrows(
        ShareAccessDeniedException.class, () -> service.listFolder(created.token(), null, ""));
    assertThrows(
        ShareAccessDeniedException.class,
        () -> service.preview(created.token(), null, "notes.txt"));
    assertThrows(
        ShareAccessDeniedException.class,
        () -> service.resolve(created.token(), null, "notes.txt"));
  }

  @Test
  void guestUploadAddsANewFileAndRecordsIt() throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.UPLOAD_ONLY, "secret");

    service.upload(
        created.token(),
        "secret",
        new MockMultipartFile("file", "invoice.pdf", "application/pdf", "pdf".getBytes()));

    assertEquals("pdf", Files.readString(tempDir.resolve("project/invoice.pdf")));
    ArgumentCaptor<SecureSendEvent> event = ArgumentCaptor.forClass(SecureSendEvent.class);
    verify(eventRepository).save(event.capture());
    assertEquals(SecureSendEvent.Action.UPLOADED, event.getValue().getAction());
    assertEquals("invoice.pdf", event.getValue().getFileName());
    verify(secureSendRepository).recordAccess(created.secureSend().getId(), NOW);
  }

  @Test
  void guestUploadIsRefusedWithoutPermissionOrPassword() throws Exception {
    CreatedSecureSend readOnly = folderLink(SecureSendMode.READ_ONLY, null);
    MockMultipartFile file = new MockMultipartFile("file", "new.txt", "text/plain", "x".getBytes());

    assertThrows(
        ShareAccessDeniedException.class, () -> service.upload(readOnly.token(), null, file));

    CreatedSecureSend protectedLink = folderLink(SecureSendMode.CONTRIBUTE, "secret");
    assertThrows(
        InvalidSecureSendPasswordException.class,
        () -> service.upload(protectedLink.token(), "wrong", file));
    assertFalse(Files.exists(tempDir.resolve("project/new.txt")));
    verify(eventRepository, never()).save(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"..", ".", "../escape.txt", "sub/file.txt", "sub\\file.txt", "bad\nname"})
  void guestUploadRejectsUnsafeNames(String name) throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.CONTRIBUTE, null);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.upload(
                created.token(),
                null,
                new MockMultipartFile("file", name, "text/plain", "x".getBytes())));
  }

  @Test
  void guestUploadNeverReplacesAnExistingFile() throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.CONTRIBUTE, null);

    assertThrows(
        ResourceAlreadyExistsException.class,
        () ->
            service.upload(
                created.token(),
                null,
                new MockMultipartFile(
                    "file", "notes.txt", "text/plain", "overwritten".getBytes())));
    assertEquals("notes", Files.readString(tempDir.resolve("project/notes.txt")));
  }

  @Test
  void guestUploadRejectsEmptyAndOversizedFiles() throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.CONTRIBUTE, null);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.upload(
                created.token(),
                null,
                new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0])));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.upload(
                created.token(),
                null,
                new MockMultipartFile(
                    "file",
                    "large.bin",
                    "application/octet-stream",
                    new byte[25 * 1024 * 1024 + 1])));
  }

  @Test
  void aGuestCanClearAnExistingFileButCannotReuseThePreviousRevision() throws Exception {
    CreatedSecureSend created = folderLink(SecureSendMode.CONTRIBUTE, "secret");
    created
        .secureSend()
        .setPermissionMask(
            GuestPermission.encode(List.of(GuestPermission.VIEW, GuestPermission.REPLACE)));
    String revision =
        service.preview(created.token(), "secret", "notes.txt").getFileResource().getETag();
    MockMultipartFile empty = new MockMultipartFile("file", "notes.txt", "text/plain", new byte[0]);

    service.replaceGuestFile(created.token(), "secret", "notes.txt", revision, empty);
    assertEquals(0, Files.size(tempDir.resolve("project/notes.txt")));
    assertThrows(
        ResourceConflictException.class,
        () ->
            service.replaceGuestFile(
                created.token(),
                "secret",
                "notes.txt",
                revision,
                new MockMultipartFile("file", "notes.txt", "text/plain", "stale".getBytes())));
    assertEquals(0, Files.size(tempDir.resolve("project/notes.txt")));
  }

  @Test
  void activityIsOnlyVisibleToTheOwner() {
    when(secureSendRepository.findByIdAndOwnerId("send-1", "intruder"))
        .thenReturn(Optional.empty());

    assertThrows(ResourceNotFoundException.class, () -> service.activity("intruder", "send-1"));
    verifyNoInteractions(eventRepository);
  }

  @Test
  void mediaTypeFallsBackToTheExtensionForPreviewableFiles() {
    assertTrue(
        SecureSendService.supportsInlinePreview(
            SecureSendService.mediaTypeOf(Path.of("scan.PDF"))));
    assertFalse(
        SecureSendService.supportsInlinePreview(
            SecureSendService.mediaTypeOf(Path.of("archive.unknownext"))));
  }
}
