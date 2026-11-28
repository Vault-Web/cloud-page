package cloudpage.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cloudpage.exceptions.InvalidPathException;
import cloudpage.exceptions.ResourceNotFoundException;
import cloudpage.model.TrashEntry;
import cloudpage.model.User;
import cloudpage.repository.TrashEntryRepository;
import cloudpage.repository.UserRepository;
import cloudpage.util.FileUtils;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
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

@ExtendWith(MockitoExtension.class)
class TrashServiceTest {

  @Mock private TrashEntryRepository trashEntryRepository;
  @Mock private UserRepository userRepository;

  private TrashService trashService;

  @TempDir Path tempDir;

  @BeforeEach
  void setUp() {
    trashService = new TrashService(trashEntryRepository, userRepository);
  }

  @Test
  void moveToTrash_movesFileIntoTrashAndSavesEntry() throws IOException {
    Files.writeString(tempDir.resolve("doc.txt"), "data");

    trashService.moveToTrash(tempDir.toString(), "user1", "doc.txt");

    assertFalse(Files.exists(tempDir.resolve("doc.txt")), "original file should be gone");
    Path trashDir = tempDir.resolve(FileUtils.TRASH_DIR);
    assertTrue(Files.isDirectory(trashDir));
    try (var entries = Files.list(trashDir)) {
      assertEquals(1, entries.count(), "exactly one file should live in the trash");
    }

    ArgumentCaptor<TrashEntry> captor = ArgumentCaptor.forClass(TrashEntry.class);
    verify(trashEntryRepository).save(captor.capture());
    TrashEntry saved = captor.getValue();
    assertEquals("user1", saved.getUserId());
    assertEquals("doc.txt", saved.getOriginalPath());
    assertEquals("doc.txt", saved.getDisplayName());
    assertEquals(4, saved.getSizeBytes());
    assertNotNull(saved.getDeletedAt());
  }

  @Test
  void moveToTrash_nonExistentFile_throwsResourceNotFound() {
    assertThrows(
        ResourceNotFoundException.class,
        () -> trashService.moveToTrash(tempDir.toString(), "user1", "ghost.txt"));
    verifyNoInteractions(trashEntryRepository);
  }

  @Test
  void restore_movesFileBackToOriginalPathAndDeletesEntry() throws IOException {
    Path trashDir = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Files.writeString(trashDir.resolve("abc"), "restored");

    TrashEntry entry = new TrashEntry();
    entry.setId("abc");
    entry.setUserId("user1");
    entry.setOriginalPath("sub/doc.txt");
    entry.setDisplayName("doc.txt");
    when(trashEntryRepository.findByIdAndUserId("abc", "user1")).thenReturn(Optional.of(entry));

    trashService.restore(tempDir.toString(), "user1", "abc", null);

    Path restored = tempDir.resolve("sub/doc.txt");
    assertTrue(Files.exists(restored), "file should be back at its original path");
    assertEquals("restored", Files.readString(restored));
    assertFalse(Files.exists(trashDir.resolve("abc")), "file should no longer be in the trash");
    verify(trashEntryRepository).delete(entry);
  }

  @Test
  void restore_unknownEntry_throwsResourceNotFound() {
    when(trashEntryRepository.findByIdAndUserId(any(), any())).thenReturn(Optional.empty());
    assertThrows(
        ResourceNotFoundException.class,
        () -> trashService.restore(tempDir.toString(), "user1", "nope", null));
  }

  @Test
  void restore_targetAlreadyExists_throwsAndKeepsExistingFile() throws IOException {
    Path trashDir = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Files.writeString(trashDir.resolve("abc"), "trashed");
    // a file was recreated at the original path after deletion — restore must not overwrite it
    Files.writeString(tempDir.resolve("doc.txt"), "current");

    TrashEntry entry = new TrashEntry();
    entry.setId("abc");
    entry.setUserId("user1");
    entry.setOriginalPath("doc.txt");
    when(trashEntryRepository.findByIdAndUserId("abc", "user1")).thenReturn(Optional.of(entry));

    assertThrows(
        FileAlreadyExistsException.class,
        () -> trashService.restore(tempDir.toString(), "user1", "abc", null));
    assertEquals("current", Files.readString(tempDir.resolve("doc.txt")));
    verify(trashEntryRepository, never()).delete(any());
  }

  @Test
  void restore_exceedsQuota_throwsAndKeepsTrashEntry() throws IOException {
    Files.write(tempDir.resolve("active.bin"), new byte[1024 * 1024]);
    Path trashDir = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Path trashed = Files.write(trashDir.resolve("abc"), new byte[] {1});

    TrashEntry entry = new TrashEntry();
    entry.setId("abc");
    entry.setUserId("user1");
    entry.setOriginalPath("restored.bin");
    entry.setSizeBytes(1);
    when(trashEntryRepository.findByIdAndUserId("abc", "user1")).thenReturn(Optional.of(entry));

    assertThrows(
        IllegalArgumentException.class,
        () -> trashService.restore(tempDir.toString(), "user1", "abc", 1L));

    assertTrue(Files.exists(trashed));
    assertFalse(Files.exists(tempDir.resolve("restored.bin")));
    verify(trashEntryRepository, never()).delete(any());
  }

  @Test
  void restore_atQuotaLimit_restoresFile() throws IOException {
    Files.write(tempDir.resolve("active.bin"), new byte[1024 * 1024 - 1]);
    Path trashDir = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Files.write(trashDir.resolve("abc"), new byte[] {1});

    TrashEntry entry = new TrashEntry();
    entry.setId("abc");
    entry.setUserId("user1");
    entry.setOriginalPath("restored.bin");
    entry.setSizeBytes(1);
    when(trashEntryRepository.findByIdAndUserId("abc", "user1")).thenReturn(Optional.of(entry));

    trashService.restore(tempDir.toString(), "user1", "abc", 1L);

    assertTrue(Files.exists(tempDir.resolve("restored.bin")));
    assertFalse(Files.exists(trashDir.resolve("abc")));
    verify(trashEntryRepository).delete(entry);
  }

  @Test
  void purge_deletesTrashFileAndEntry() throws IOException {
    Path trashDir = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Files.writeString(trashDir.resolve("xyz"), "bye");

    TrashEntry entry = new TrashEntry();
    entry.setId("xyz");
    entry.setUserId("user1");
    when(trashEntryRepository.findByIdAndUserId("xyz", "user1")).thenReturn(Optional.of(entry));

    trashService.purge(tempDir.toString(), "user1", "xyz");

    assertFalse(Files.exists(trashDir.resolve("xyz")));
    verify(trashEntryRepository).delete(entry);
  }

  @Test
  void purgeExpired_deletesExpiredFilesAndEntries() throws IOException {
    Path trashDir = Files.createDirectory(tempDir.resolve(FileUtils.TRASH_DIR));
    Files.writeString(trashDir.resolve("old"), "stale");

    TrashEntry entry = new TrashEntry();
    entry.setId("old");
    entry.setUserId("user1");
    entry.setDeletedAt(Instant.EPOCH);

    User user = new User();
    user.setId("user1");
    user.setRootFolderPath(tempDir.toString());

    when(trashEntryRepository.findByDeletedAtBefore(any())).thenReturn(List.of(entry));
    when(userRepository.findById("user1")).thenReturn(Optional.of(user));
    when(trashEntryRepository.findByIdAndUserId("old", "user1")).thenReturn(Optional.of(entry));

    trashService.purgeExpired();

    assertFalse(Files.exists(trashDir.resolve("old")), "expired trash file should be deleted");
    verify(trashEntryRepository).delete(entry);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", ".", "a/..", ".trash", "../outside"})
  void moveFolder_refusesPathsOutsideActiveFolders(String path) throws IOException {
    Path trash = Files.createDirectory(tempDir.resolve(".trash"));
    Path item = Files.writeString(trash.resolve("kept"), "existing trash");
    Path active = Files.writeString(tempDir.resolve("active.txt"), "active file");

    assertThrows(
        InvalidPathException.class,
        () -> trashService.moveFolderToTrash(tempDir.toString(), "user1", path));

    assertEquals("existing trash", Files.readString(item));
    assertEquals("active file", Files.readString(active));
    verifyNoInteractions(trashEntryRepository);
  }

  @Test
  void moveFolder_roundTripsNestedFilesAndEmptyDirectories() throws IOException {
    Path folder = Files.createDirectory(tempDir.resolve("project"));
    Path nested = Files.createDirectory(folder.resolve("nested"));
    Files.createDirectory(nested.resolve("empty"));
    Files.writeString(nested.resolve("note.txt"), "content");

    trashService.moveFolderToTrash(tempDir.toString(), "user1", "project");

    ArgumentCaptor<TrashEntry> captor = ArgumentCaptor.forClass(TrashEntry.class);
    verify(trashEntryRepository).save(captor.capture());
    TrashEntry entry = captor.getValue();
    assertEquals(7, entry.getSizeBytes());
    assertEquals("project", entry.getOriginalPath());
    assertTrue(Files.notExists(folder));
    assertEquals(0, FileUtils.calculateDirectorySize(tempDir));

    when(trashEntryRepository.findByIdAndUserId(entry.getId(), "user1"))
        .thenReturn(Optional.of(entry));
    assertThrows(
        IllegalArgumentException.class,
        () -> trashService.restore(tempDir.toString(), "user1", entry.getId(), 0L));
    trashService.restore(tempDir.toString(), "user1", entry.getId(), 1L);

    assertEquals("content", Files.readString(nested.resolve("note.txt")));
    assertTrue(Files.isDirectory(nested.resolve("empty")));
    verify(trashEntryRepository).delete(entry);
  }

  @Test
  void moveFolder_restoresWholeTreeWhenMetadataWriteFails() throws IOException {
    Path folder = Files.createDirectory(tempDir.resolve("project"));
    Path file = Files.writeString(folder.resolve("note.txt"), "content");
    when(trashEntryRepository.save(any())).thenThrow(new IllegalStateException("db unavailable"));

    assertThrows(
        IllegalStateException.class,
        () -> trashService.moveFolderToTrash(tempDir.toString(), "user1", "project"));

    assertEquals("content", Files.readString(file));
    try (var items = Files.list(tempDir.resolve(".trash"))) {
      assertEquals(0, items.count());
    }
  }

  @Test
  void purge_retriesAnInterruptedDirectoryPurge() throws IOException {
    Path trash = Files.createDirectory(tempDir.resolve(".trash"));
    Path pending = Files.createDirectory(trash.resolve("dir.purging"));
    Path contents = Files.createDirectories(pending.resolve("docs"));
    Files.writeString(contents.resolve("remaining.txt"), "part of a pending purge");

    TrashEntry entry = new TrashEntry();
    entry.setId("dir");
    entry.setUserId("user1");
    entry.setOriginalPath("project");
    when(trashEntryRepository.findByIdAndUserId("dir", "user1")).thenReturn(Optional.of(entry));

    assertThrows(
        ResourceNotFoundException.class,
        () -> trashService.restore(tempDir.toString(), "user1", "dir", null));
    trashService.purge(tempDir.toString(), "user1", "dir");

    assertTrue(Files.notExists(pending));
    assertTrue(Files.notExists(tempDir.resolve("project")));
    verify(trashEntryRepository).delete(entry);
  }

  @Test
  void restore_movesFolderBackToTrashWhenMetadataRemovalFails() throws IOException {
    Path trash = Files.createDirectory(tempDir.resolve(".trash"));
    Path contents = Files.createDirectories(trash.resolve("dir/nested"));
    Files.writeString(contents.resolve("note.txt"), "content");

    TrashEntry entry = new TrashEntry();
    entry.setId("dir");
    entry.setUserId("user1");
    entry.setOriginalPath("project");
    when(trashEntryRepository.findByIdAndUserId("dir", "user1")).thenReturn(Optional.of(entry));
    doThrow(new IllegalStateException("db unavailable")).when(trashEntryRepository).delete(entry);

    assertThrows(
        IllegalStateException.class,
        () -> trashService.restore(tempDir.toString(), "user1", "dir", null));

    assertTrue(Files.notExists(tempDir.resolve("project")));
    assertEquals("content", Files.readString(contents.resolve("note.txt")));
  }
}
