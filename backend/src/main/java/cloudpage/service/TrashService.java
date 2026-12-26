package cloudpage.service;

import cloudpage.dto.TrashEntryDto;
import cloudpage.exceptions.InvalidPathException;
import cloudpage.exceptions.ResourceNotFoundException;
import cloudpage.model.TrashEntry;
import cloudpage.model.User;
import cloudpage.repository.TrashEntryRepository;
import cloudpage.repository.UserRepository;
import cloudpage.util.FileUtils;
import cloudpage.util.StorageQuotaLock;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Implements a per-user trash (soft delete). Deleting a file or folder moves it into a hidden
 * {@code .trash} directory under the user's root and records it in the database, from where it can
 * be listed, restored, or permanently removed. Entries whose retention period has elapsed are
 * purged automatically on a schedule.
 *
 * <p>The trash directory lives inside the user's root so it stays within the existing path security
 * boundary; it is excluded from normal folder listings.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class TrashService {

  private final TrashEntryRepository trashEntryRepository;
  private final UserRepository userRepository;

  @Value("${cloudpage.trash.retention-days:30}")
  private int retentionDays;

  /** Moves a file into the owning user's trash. */
  public void moveToTrash(String rootPath, String userId, String relativeFilePath)
      throws IOException {
    moveToTrash(rootPath, userId, relativeFilePath, false);
  }

  /** Moves an entire directory, including empty subdirectories, into the user's trash. */
  public void moveFolderToTrash(String rootPath, String userId, String relativeFolderPath)
      throws IOException {
    moveToTrash(rootPath, userId, relativeFolderPath, true);
  }

  private void moveToTrash(String rootPath, String userId, String relativePath, boolean folder)
      throws IOException {
    Path root = Paths.get(rootPath).toRealPath();
    StorageQuotaLock.withLock(root, () -> moveToTrashLocked(root, userId, relativePath, folder));
  }

  private void moveToTrashLocked(Path root, String userId, String relativePath, boolean folder)
      throws IOException {
    Path resolved = activeItem(root, relativePath);
    Path source = Paths.get(root.toString(), relativePath).normalize();
    if (folder) {
      if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResourceNotFoundException("Folder", "FolderPath", relativePath);
      }
    } else if (!Files.isRegularFile(resolved)) {
      throw new ResourceNotFoundException("File", "FilePath", relativePath);
    }

    String id = UUID.randomUUID().toString();
    long size = folder ? folderSize(source) : Files.size(source);
    Path target = trashPath(root, id);
    Files.createDirectories(target.getParent());
    Files.move(source, target);

    TrashEntry entry = new TrashEntry();
    entry.setId(id);
    entry.setUserId(userId);
    entry.setOriginalPath(root.relativize(source).toString());
    entry.setDisplayName(source.getFileName().toString());
    entry.setDeletedAt(Instant.now());
    entry.setSizeBytes(size);
    try {
      trashEntryRepository.save(entry);
      restoreOnRollback(root, id, entry.getOriginalPath());
    } catch (RuntimeException e) {
      moveBack(target, source, e);
      throw e;
    }
  }

  /**
   * Lists the current contents of a user's trash.
   *
   * @param userId the id of the owning user
   * @return the trashed entries belonging to the user
   */
  public List<TrashEntryDto> listTrash(String userId) {
    return trashEntryRepository.findByUserId(userId).stream()
        .map(
            entry ->
                new TrashEntryDto(
                    entry.getId(),
                    entry.getDisplayName(),
                    entry.getOriginalPath(),
                    entry.getDeletedAt(),
                    entry.getSizeBytes()))
        .toList();
  }

  /** Restores an item and all of its contents to its original location. */
  public void restore(String rootPath, String userId, String entryId, Long quotaMb)
      throws IOException {
    Path root = Paths.get(rootPath).toRealPath();
    StorageQuotaLock.withLock(
        root,
        () -> {
          TrashEntry entry = requireEntry(entryId, userId);
          Path trashed = trashPath(root, entry.getId());
          if (Files.notExists(trashed, LinkOption.NOFOLLOW_LINKS)) {
            throw new ResourceNotFoundException("TrashEntry", "id", entryId);
          }

          Path target = activeItem(root, entry.getOriginalPath());
          if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(
                "Cannot restore: an item already exists at " + entry.getOriginalPath());
          }
          FileUtils.validateStorageSizeWithinQuota(root.toString(), entry.getSizeBytes(), quotaMb);
          Files.createDirectories(target.getParent());
          Files.move(trashed, target);
          try {
            trashEntryRepository.delete(entry);
          } catch (RuntimeException e) {
            moveBack(target, trashed, e);
            throw e;
          }
        });
  }

  /** Permanently removes an item from the owning user's trash. */
  public void purge(String rootPath, String userId, String entryId) throws IOException {
    Path root = Paths.get(rootPath).toRealPath();
    StorageQuotaLock.withLock(root, () -> purgeLocked(root, requireEntry(entryId, userId)));
  }

  /** Permanently removes expired trash entries on the configured schedule. */
  @Scheduled(cron = "${cloudpage.trash.cleanup-cron:0 0 3 * * *}")
  public void purgeExpired() {
    Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
    for (TrashEntry entry : trashEntryRepository.findByDeletedAtBefore(cutoff)) {
      User user = userRepository.findById(entry.getUserId()).orElse(null);
      if (user == null) {
        trashEntryRepository.delete(entry);
        continue;
      }
      try {
        Path root = Paths.get(user.getRootFolderPath()).toRealPath();
        StorageQuotaLock.withLock(
            root,
            () -> {
              TrashEntry current =
                  trashEntryRepository
                      .findByIdAndUserId(entry.getId(), entry.getUserId())
                      .orElse(null);
              if (current != null && !current.getDeletedAt().isAfter(cutoff)) {
                purgeLocked(root, current);
              }
            });
      } catch (IOException | InvalidPathException e) {
        log.warn("Failed to purge expired trash entry {}: {}", entry.getId(), e.getMessage());
      }
    }
  }

  private TrashEntry requireEntry(String entryId, String userId) {
    return trashEntryRepository
        .findByIdAndUserId(entryId, userId)
        .orElseThrow(() -> new ResourceNotFoundException("TrashEntry", "id", entryId));
  }

  private void purgeLocked(Path root, TrashEntry entry) throws IOException {
    Path stored = trashPath(root, entry.getId());
    // Hide the entry from restore before deleting any child. An interrupted purge can resume.
    Path pending = stored.resolveSibling(stored.getFileName() + ".purging");
    if (Files.exists(stored, LinkOption.NOFOLLOW_LINKS)) {
      Files.move(stored, pending);
    }
    if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
      Files.walkFileTree(
          pending,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              Files.delete(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error)
                throws IOException {
              if (error != null) {
                throw error;
              }
              Files.delete(dir);
              return FileVisitResult.CONTINUE;
            }
          });
    }
    trashEntryRepository.delete(entry);
  }

  private static Path activeItem(Path root, String relativePath) throws IOException {
    if (relativePath.isBlank()) {
      throw new InvalidPathException("An item path is required");
    }
    Path resolved = FileUtils.resolveActivePath(root.toString(), relativePath);
    if (resolved.equals(root)) {
      throw new InvalidPathException("The storage root cannot be moved to or from trash");
    }
    return resolved;
  }

  private static Path trashPath(Path root, String id) {
    Path directory = root.resolve(FileUtils.TRASH_DIR);
    Path stored = directory.resolve(id).normalize();
    if (!directory.equals(stored.getParent()) || Files.isSymbolicLink(directory)) {
      throw new InvalidPathException("Invalid trash storage path");
    }
    return stored;
  }

  private static long folderSize(Path folder) throws IOException {
    class SizeVisitor extends SimpleFileVisitor<Path> {
      long size;

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
        if (attrs.isRegularFile()) {
          size = Math.addExact(size, attrs.size());
        }
        return FileVisitResult.CONTINUE;
      }
    }
    SizeVisitor visitor = new SizeVisitor();
    Files.walkFileTree(folder, visitor);
    return visitor.size;
  }

  private static void restoreOnRollback(Path root, String id, String originalPath) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          private boolean commitPhaseStarted;

          @Override
          public void beforeCommit(boolean readOnly) {
            commitPhaseStarted = true;
          }

          @Override
          public void afterCompletion(int status) {
            // Spring also reports STATUS_UNKNOWN when rollback fails before any commit attempt.
            if (status == STATUS_UNKNOWN && commitPhaseStarted) {
              log.warn(
                  "Unknown transaction outcome for trash entry {} ({}), leaving it in trash",
                  id,
                  originalPath);
            } else if (status == STATUS_ROLLED_BACK || status == STATUS_UNKNOWN) {
              try {
                StorageQuotaLock.withLock(
                    root, () -> Files.move(trashPath(root, id), activeItem(root, originalPath)));
              } catch (IOException | RuntimeException e) {
                log.error(
                    "Failed to restore trash entry {} to {} after rollback", id, originalPath, e);
              }
            }
          }
        });
  }

  private static void moveBack(Path source, Path target, RuntimeException originalFailure) {
    try {
      Files.move(source, target);
    } catch (IOException rollbackFailure) {
      originalFailure.addSuppressed(rollbackFailure);
    }
  }
}
