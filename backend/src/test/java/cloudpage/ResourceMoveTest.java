package cloudpage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;

import cloudpage.controller.FileController;
import cloudpage.controller.FolderController;
import cloudpage.dto.ResourceShareDto;
import cloudpage.exceptions.ResourceAlreadyExistsException;
import cloudpage.exceptions.SecureSendUnavailableException;
import cloudpage.exceptions.ShareAccessDeniedException;
import cloudpage.model.GuestPermission;
import cloudpage.model.SecureSendEvent;
import cloudpage.model.SharePermission;
import cloudpage.model.User;
import cloudpage.repository.ResourceShareRepository;
import cloudpage.repository.SecureSendEventRepository;
import cloudpage.repository.SecureSendRepository;
import cloudpage.repository.UserRepository;
import cloudpage.service.FileService;
import cloudpage.service.FolderService;
import cloudpage.service.ResourceMoveService;
import cloudpage.service.ResourceShareService;
import cloudpage.service.SecureSendService;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:moves",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.jpa.show-sql=false"
    })
@WithMockUser("owner")
class ResourceMoveTest {
  @Configuration
  @EnableAutoConfiguration
  @ComponentScan(basePackageClasses = ResourceShareService.class)
  @Import({FileController.class, FolderController.class, BCryptPasswordEncoder.class})
  static class Config {}

  @Autowired FileController files;
  @Autowired FolderController folders;
  @Autowired FileService fileService;
  @Autowired FolderService folderService;
  @Autowired ResourceMoveService moves;
  @Autowired ResourceShareService shares;
  @Autowired SecureSendService sends;
  @Autowired UserRepository users;
  @Autowired ResourceShareRepository grants;
  @Autowired SecureSendRepository links;
  @Autowired JdbcTemplate db;
  @Autowired PlatformTransactionManager transactions;
  @MockitoBean SecureSendEventRepository events;
  @TempDir Path root;
  private User owner;
  private User recipient;

  @BeforeEach
  void setUp() {
    grants.deleteAll();
    links.deleteAll();
    owner = user("owner", root);
    recipient = user("recipient", root.resolve("recipient"));
  }

  private User user(String name, Path directory) {
    User user = new User();
    user.setId(name);
    user.setUsername(name);
    user.setRootFolderPath(directory.toString());
    return users.save(user);
  }

  private ResourceShareDto share(String path) throws IOException {
    return shares.create(owner, path, recipient.getUsername(), Set.of(SharePermission.VIEW));
  }

  private String guestEditor() throws IOException {
    return sends
        .create(
            owner,
            "shared",
            Instant.now().plusSeconds(3600),
            null,
            null,
            List.of(GuestPermission.VIEW, GuestPermission.RENAME))
        .token();
  }

  @Test
  void renamedFileStaysSharedWithoutExposingNewContentsAtOldPath() throws IOException {
    Path old = Files.writeString(root.resolve("old.txt"), "shared");
    var file = share("old.txt");
    User second = user("second", root.resolve("second"));
    var editor = shares.create(owner, "old.txt", "second", Set.of(SharePermission.EDIT));
    var link = sends.create(owner, "old.txt", null, null);

    files.renameOrMoveFile("./old.txt", "unused/../new.txt");
    Files.writeString(old, "private");

    assertThat(shares.listReceived(recipient))
        .singleElement()
        .satisfies(
            moved -> {
              assertThat(moved.id()).isEqualTo(file.id());
              assertThat(moved.relativePath()).isEqualTo("new.txt");
              assertThat(moved.displayName()).isEqualTo("new.txt");
              assertThat(moved.permissions()).containsExactly(SharePermission.VIEW);
            });
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .hasContent("shared");
    assertThatThrownBy(() -> shares.resolveFile(file.id(), recipient, "", SharePermission.EDIT))
        .isInstanceOf(ShareAccessDeniedException.class);
    assertThat(shares.resolveFile(editor.id(), second, "", SharePermission.EDIT).path())
        .hasContent("shared");
    assertThat(sends.describe(link.token()).fileName()).isEqualTo("new.txt");
    assertThat(sends.resolve(link.token(), null, "").getPath()).hasContent("shared");
  }

  @ParameterizedTest
  @CsvSource({"Projekt,Projekt2", "P%_t,Projekt"})
  void movingFolderUpdatesOnlyItsOwnTreeAndOwner(String folder, String sibling) throws IOException {
    Path other = Files.createDirectory(root.resolve("other"));
    User otherOwner = user("other", other);
    Files.createDirectory(other.resolve(folder));
    Files.createDirectory(root.resolve("archive"));
    Files.writeString(Files.createDirectory(root.resolve(sibling)).resolve("file"), "sibling");
    Files.createDirectories(root.resolve(folder + "/nested"));
    String child = folder + "/nested/file.txt";
    Files.writeString(root.resolve(child), "original");
    share(folder);
    share(child);
    share(sibling + "/file");
    shares.create(otherOwner, folder, recipient.getUsername(), Set.of(SharePermission.VIEW));
    var link = sends.create(owner, child, null, null);

    folders.renameOrMoveFolder(folder, "archive/moved", false);

    assertThat(shares.listReceived(recipient))
        .extracting(ResourceShareDto::relativePath)
        .containsExactlyInAnyOrder(
            "archive/moved", "archive/moved/nested/file.txt", sibling + "/file", folder);
    assertThat(shares.listOwned(owner))
        .extracting(ResourceShareDto::displayName)
        .containsExactlyInAnyOrder("moved", "file.txt", "file");
    assertThat(sends.resolve(link.token(), null, "").getPath())
        .isEqualTo(root.resolve("archive/moved/nested/file.txt"));
  }

  @Test
  void recipientAndGuestRenamesFollowTheOwnersNestedShares() throws IOException {
    Files.createDirectories(root.resolve("shared/sub"));
    Files.writeString(root.resolve("shared/sub/file"), "original");
    var editor = shares.create(owner, "shared", "recipient", Set.of(SharePermission.EDIT));
    var file = share("shared/sub/file");
    var link = sends.create(owner, "shared/sub/file", null, null);
    String guest = guestEditor();

    shares.renameInShare(editor.id(), recipient, "sub", "folder");
    sends.renameGuestEntry(guest, null, "folder/file", "renamed");

    Path target = root.resolve("shared/folder/renamed");
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(target);
    assertThat(sends.resolve(link.token(), null, "").getPath()).isEqualTo(target);
  }

  @Test
  void failedGuestActivityRollsBackTheMoveAndBothGrants() throws IOException {
    Files.createDirectory(root.resolve("shared"));
    Path old = Files.writeString(root.resolve("shared/file"), "original");
    var file = share("shared/file");
    var link = sends.create(owner, "shared/file", null, null);
    String guest = guestEditor();
    var failure = new DataAccessResourceFailureException("Cannot save activity");
    when(events.save(argThat(event -> event.getAction() == SecureSendEvent.Action.RENAMED)))
        .thenAnswer(
            invocation -> {
              grants.flush();
              assertThat(root.resolve("shared/new")).hasContent("original");
              throw failure;
            });

    assertThatThrownBy(() -> sends.renameGuestEntry(guest, null, "file", "new")).isSameAs(failure);

    assertThat(old).hasContent("original");
    assertThat(root.resolve("shared/new")).doesNotExist();
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(old);
    assertThat(sends.resolve(link.token(), null, "").getPath()).isEqualTo(old);
  }

  @Test
  void databaseRejectingNewPathRestoresTheFileAndMemberShare() throws IOException {
    Path old = Files.writeString(root.resolve("file"), "original");
    var file = share("file");
    var link = sends.create(owner, "file", null, null);
    db.execute(
        "alter table secure_sends add constraint reject_move check (display_name <> 'blocked')");
    try {
      assertThatThrownBy(() -> files.renameOrMoveFile("file", "blocked"))
          .isInstanceOf(DataIntegrityViolationException.class);
    } finally {
      db.execute("alter table secure_sends drop constraint reject_move");
    }

    assertThat(old).hasContent("original");
    assertThat(root.resolve("blocked")).doesNotExist();
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(old);
    assertThat(sends.resolve(link.token(), null, "").getPath()).isEqualTo(old);
  }

  @Test
  void movingAFolderDoesNotWaitForAGuestHoldingItsLinkLock() throws Exception {
    Files.createDirectory(root.resolve("shared"));
    var folder = share("shared");
    var link = sends.create(owner, "shared", null, null);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var transaction = transactions.getTransaction(null);
      try {
        links.lockByIdAndOwnerId(link.secureSend().getId(), owner.getId()).orElseThrow();
        var move =
            executor.submit(
                () -> {
                  moves.move(root.toString(), owner.getId(), "shared", "renamed");
                  return null;
                });
        assertThatThrownBy(() -> move.get(1, TimeUnit.SECONDS))
            .hasCauseInstanceOf(PessimisticLockingFailureException.class);
      } finally {
        transactions.rollback(transaction);
      }
    }

    assertThat(root.resolve("shared")).isDirectory();
    assertThat(shares.listReceived(recipient))
        .extracting(ResourceShareDto::id)
        .containsExactly(folder.id());
  }

  @Test
  void missingDestinationParentRollsBackBothPathUpdates() throws IOException {
    Path original = Files.writeString(root.resolve("file"), "original");
    var file = share("file");
    var link = sends.create(owner, "file", null, null);

    assertThatThrownBy(() -> files.renameOrMoveFile("file", "missing/new"))
        .isInstanceOf(IOException.class);

    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(original);
    assertThat(sends.resolve(link.token(), null, "").getPath()).isEqualTo(original);
  }

  @Test
  void uploadCannotTakeTheOldNameBeforeRollback() throws Exception {
    var file = new MockMultipartFile("file", "original", "text/plain", "new".getBytes());
    assertOldPathReserved(
        () -> fileService.uploadFile(root.toString(), "", file, null),
        ResourceAlreadyExistsException.class);
  }

  @Test
  void folderCreationCannotTakeTheOldNameBeforeRollback() throws Exception {
    assertOldPathReserved(
        () -> folderService.createFolder(root.toString(), "", "original"),
        FileAlreadyExistsException.class);
  }

  @Test
  void uploadCannotCreateItsParentAtTheOldPathBeforeRollback() throws Exception {
    var child = new MockMultipartFile("file", "child", "text/plain", "new".getBytes());
    assertOldPathReserved(
        () -> fileService.uploadFile(root.toString(), "original", child, null), IOException.class);
  }

  private void assertOldPathReserved(Callable<?> create, Class<? extends Exception> conflict)
      throws Exception {
    Path original = Files.writeString(root.resolve("original"), "shared");
    var file = share("original");
    var started = new CountDownLatch(1);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var transaction = transactions.getTransaction(null);
      Future<?> attempt;
      try {
        files.renameOrMoveFile("original", "moved");
        assertThat(root.resolve("moved")).hasContent("shared");
        attempt =
            executor.submit(
                () -> {
                  started.countDown();
                  return create.call();
                });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> attempt.get(300, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        assertThat(original).doesNotExist();
      } finally {
        transactions.rollback(transaction);
      }
      assertThatThrownBy(() -> attempt.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(conflict);
    }

    assertThat(original).hasContent("shared");
    assertThat(root.resolve("moved")).doesNotExist();
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(original);
  }

  @Test
  void successiveMovesInOneTransactionAreUndoneInReverseOrder() throws IOException {
    Path original = Files.writeString(root.resolve("file"), "original");
    var file = share("file");
    var transaction = transactions.getTransaction(null);
    try {
      shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW);
      files.renameOrMoveFile("file", "intermediate");
      files.renameOrMoveFile("intermediate", "final");
      assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
          .isEqualTo(root.resolve("final"));
    } finally {
      transactions.rollback(transaction);
    }

    assertThat(original).hasContent("original");
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(original);
  }

  @Test
  void occupiedDestinationLeavesBothSharesInPlace() throws IOException {
    Files.writeString(root.resolve("first"), "original");
    Files.writeString(root.resolve("second"), "private");
    share("first");
    share("second");
    var before = shares.listReceived(recipient);

    assertThatThrownBy(() -> files.renameOrMoveFile("first", "second"))
        .isInstanceOf(ResourceAlreadyExistsException.class);

    assertThat(shares.listReceived(recipient)).containsExactlyInAnyOrderElementsOf(before);
  }

  @Test
  void moveCannotExposePrivateFileThroughAnUnrevokedShareAtTheDestination() throws IOException {
    Files.writeString(root.resolve("old"), "shared");
    share("old");
    files.deleteFile("old");
    Files.writeString(root.resolve("private"), "private");

    assertThatThrownBy(() -> files.renameOrMoveFile("private", "old"))
        .isInstanceOf(ResourceAlreadyExistsException.class);

    assertThat(shares.listReceived(recipient)).isEmpty();
    assertThat(root.resolve("private")).hasContent("private");
  }

  @Test
  void movingThroughAnAliasFollowsTheEntryButMovingTheAliasLeavesItsTargetAlone()
      throws IOException {
    Path folder = Files.createDirectory(root.resolve("actual"));
    Files.createSymbolicLink(root.resolve("alias"), folder);
    Files.writeString(folder.resolve("file"), "original");
    var file = share("alias/file");
    var link = sends.create(owner, "alias", null, null);

    files.renameOrMoveFile("alias/file", "alias/new");
    folders.renameOrMoveFolder("alias", "renamed", false);

    assertThat(sends.resolve(link.token(), null, "new").getPath()).isEqualTo(folder.resolve("new"));
    assertThat(shares.resolveFile(file.id(), recipient, "", SharePermission.VIEW).path())
        .isEqualTo(folder.resolve("new"));
  }

  @Test
  void movingAReplacementDoesNotRebindAnInvalidGuestLink() throws IOException {
    Path original = Files.writeString(root.resolve("file"), "original");
    var link = sends.create(owner, "file", null, null);
    Files.move(original, root.resolve("aside"));
    Files.writeString(original, "private");
    files.renameOrMoveFile("file", "new");

    assertThatThrownBy(() -> sends.resolve(link.token(), null, ""))
        .isInstanceOf(SecureSendUnavailableException.class);
  }
}
