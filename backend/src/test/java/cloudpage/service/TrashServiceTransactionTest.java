package cloudpage.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import cloudpage.model.GuestPermission;
import cloudpage.model.User;
import cloudpage.repository.SecureSendEventRepository;
import cloudpage.repository.TrashEntryRepository;
import cloudpage.repository.UserRepository;
import cloudpage.util.FileUtils;
import jakarta.persistence.EntityManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

@SpringBootTest(
    properties = {
      // Keep H2 alive across the disconnect without returning a closed connection to a pool.
      "spring.datasource.type=org.h2.jdbcx.JdbcDataSource",
      "spring.datasource.url=jdbc:h2:mem:trash;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.jpa.show-sql=false",
      "server.ssl.enabled=false",
      "jwt.secret=trash-test-fixture-key-not-for-production",
      "cloudpage.virus-scan.enabled=false"
    })
class TrashServiceTransactionTest {
  @TempDir Path root;

  @Autowired private TrashService trash;
  @Autowired private TrashEntryRepository entries;
  @Autowired private EntityManager entityManager;
  @Autowired private SecureSendService sends;
  @Autowired private UserRepository users;
  @MockitoBean private SecureSendEventRepository events;

  @Test
  void failedGuestActivityRestoresFileAfterTrashEntryWasFlushed() throws IOException {
    Path shared = Files.createDirectory(root.resolve("shared"));
    Path file = Files.writeString(shared.resolve("note.txt"), "original");
    User owner = new User();
    owner.setId("owner");
    owner.setRootFolderPath(root.toString());
    users.save(owner);
    var link =
        sends.create(
            owner,
            "shared",
            Instant.now().plusSeconds(3600),
            null,
            null,
            List.of(GuestPermission.VIEW, GuestPermission.DELETE));
    var failure = new IllegalStateException("Activity failed");
    when(events.save(any()))
        .thenAnswer(
            invocation -> {
              entries.flush();
              assertEquals(1, entries.count());
              throw failure;
            });

    assertSame(
        failure,
        assertThrows(
            IllegalStateException.class,
            () -> sends.trashGuestEntry(link.token(), null, "note.txt")));

    assertTrashEmpty();
    assertEquals("original", Files.readString(file));
  }

  @Test
  @Transactional
  void rollbackRestoresFileEvenWhenTheDatabaseConnectionIsLost() throws IOException {
    Path file = Files.writeString(root.resolve("note.txt"), "original");
    trash.moveToTrash(root.toString(), "owner", "note.txt");
    entries.flush();
    entityManager.unwrap(Session.class).doWork(Connection::close);

    assertThrows(JpaSystemException.class, TestTransaction::end);

    assertTrashEmpty();
    assertEquals("original", Files.readString(file));
  }

  @Test
  @Transactional
  void rollbackRestoresNestedFilesAndEmptyDirectories() throws IOException {
    Path nested = Files.createDirectories(root.resolve("project/nested"));
    Path empty = Files.createDirectory(nested.resolve("empty"));
    Path file = Files.writeString(nested.resolve("note.txt"), "original");

    trash.moveFolderToTrash(root.toString(), "owner", "project");
    entries.flush();
    TestTransaction.end();

    assertTrashEmpty();
    assertTrue(Files.isDirectory(empty));
    assertEquals("original", Files.readString(file));
  }

  @Test
  @Transactional
  @ExtendWith(OutputCaptureExtension.class)
  void rollbackKeepsBothFilesAndLogsTrashIdWhenPathIsTaken(CapturedOutput output)
      throws IOException {
    Path file = Files.writeString(root.resolve("note.txt"), "original");
    trash.moveToTrash(root.toString(), "owner", "note.txt");
    String id = entries.findByUserId("owner").getFirst().getId();
    Files.writeString(file, "new");

    TestTransaction.end();

    assertEquals(0, entries.count());
    assertEquals("new", Files.readString(file));
    assertEquals("original", Files.readString(root.resolve(FileUtils.TRASH_DIR).resolve(id)));
    assertThat(output).contains(id, "note.txt");
  }

  @Test
  @Transactional
  void unknownCommitOutcomeLeavesFileInTrash() throws IOException {
    Path file = Files.writeString(root.resolve("note.txt"), "original");
    trash.moveToTrash(root.toString(), "owner", "note.txt");

    TransactionSynchronizationUtils.triggerBeforeCommit(false);
    TransactionSynchronizationUtils.triggerAfterCompletion(
        TransactionSynchronization.STATUS_UNKNOWN);

    assertTrue(Files.notExists(file));
    String id = entries.findByUserId("owner").getFirst().getId();
    assertEquals("original", Files.readString(root.resolve(FileUtils.TRASH_DIR).resolve(id)));
  }

  private void assertTrashEmpty() throws IOException {
    assertEquals(0, entries.count());
    try (var items = Files.list(root.resolve(FileUtils.TRASH_DIR))) {
      assertEquals(0, items.count());
    }
  }
}
