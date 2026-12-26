package cloudpage.util;

import cloudpage.exceptions.InvalidPathException;
import cloudpage.exceptions.ResourceAlreadyExistsException;
import cloudpage.exceptions.StorageQuotaExceededException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Contains utility functions for handling and processing files */
@Slf4j
public final class FileUtils {

  /** Name of the per-user trash directory, relative to the user's root. */
  public static final String TRASH_DIR = ".trash";

  private FileUtils() {
    throw new IllegalStateException("Utility class");
  }

  public static void validatePath(String rootPath, Path path) throws IOException {
    FileUtils.validateAndResolvePathWithinRoot(rootPath, path);
  }

  public static void validatePath(Path rootPath, Path path) throws IOException {
    FileUtils.validateAndResolvePathWithinRoot(rootPath, path);
  }

  /** Resolves a path for ordinary file access, keeping the Trash storage private. */
  public static Path resolveActivePath(String rootPath, String relativePath) throws IOException {
    rejectTrashPath(Paths.get(relativePath).normalize());
    Path rootReal = Paths.get(rootPath).toRealPath().normalize();
    Path requested = Paths.get(rootPath, relativePath).normalize();
    Path resolved = validateAndResolvePathWithinRoot(rootReal, requested);
    rejectTrashPath(rootReal.relativize(resolved));
    return resolved;
  }

  /**
   * Validates that a path stays within the user's root directory, guarding against path traversal.
   * Existing paths are resolved through symbolic links; for a non-existent path the existing parent
   * directory is resolved instead so the intended location can still be checked.
   *
   * @param rootPath the root directory of the user, used as a security boundary, as String
   * @param path the path to validate
   * @return The resolved path
   * @throws IOException if the real path cannot be resolved
   * @throws InvalidPathException if the path resolves outside the user's root directory
   */
  public static Path validateAndResolvePathWithinRoot(String rootPath, Path path)
      throws IOException {
    return validateAndResolvePathWithinRoot(Paths.get(rootPath).toRealPath().normalize(), path);
  }

  /**
   * Validates that a path stays within the user's root directory, guarding against path traversal.
   * Existing paths are resolved through symbolic links; for a non-existent path the existing parent
   * directory is resolved instead so the intended location can still be checked.
   *
   * @param rootReal the root directory of the user, used as a security boundary
   * @param path the path to validate
   * @return The resolved path
   * @throws IOException if the real path cannot be resolved
   * @throws InvalidPathException if the path resolves outside the user's root directory
   */
  public static Path validateAndResolvePathWithinRoot(Path rootReal, Path path) throws IOException {
    Path requested = path.toAbsolutePath().normalize();
    Path ancestor = requested;
    while (Files.notExists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
      ancestor = ancestor.getParent();
    }
    Path pathReal = ancestor.toRealPath().resolve(ancestor.relativize(requested)).normalize();

    if (!pathReal.startsWith(rootReal)) {
      throw new InvalidPathException("Path traversal attempt detected: " + path);
    }

    return pathReal;
  }

  public static void move(
      String rootPath, String relativeSourcePath, String relativeDestinationPath)
      throws IOException {
    move(rootPath, relativeSourcePath, relativeDestinationPath, (source, target) -> {});
  }

  public static void move(
      String rootPath,
      String relativeSourcePath,
      String relativeDestinationPath,
      BiConsumer<Path, Path> beforeMove)
      throws IOException {
    Path source = Paths.get(rootPath, relativeSourcePath).normalize();
    Path target = Paths.get(rootPath, relativeDestinationPath).normalize();
    StorageQuotaLock.withMoveLock(
        Paths.get(rootPath),
        () -> {
          Path root = Paths.get(rootPath).toRealPath();
          Path realSource = resolveActivePath(rootPath, relativeSourcePath);
          if (realSource.equals(root)) {
            throw new InvalidPathException("Cannot move the storage root");
          }
          rejectTrashPath(Paths.get(relativeDestinationPath).normalize());
          // A dangling link is still an occupied destination and must never be replaced.
          if (!source.equals(target) && Files.isSymbolicLink(target)) {
            throw new ResourceAlreadyExistsException(
                "Destination already exists: " + relativeDestinationPath);
          }
          Path realTarget = resolveActivePath(rootPath, relativeDestinationPath);
          boolean moving = Files.notExists(target, LinkOption.NOFOLLOW_LINKS);
          // Files.move moves a symlink itself, not the resource pinned by a grant.
          if (moving && !Files.isSymbolicLink(source)) {
            beforeMove.accept(root.relativize(realSource), root.relativize(realTarget));
          }
          try {
            Files.move(source, target);
          } catch (FileAlreadyExistsException e) {
            throw new ResourceAlreadyExistsException(
                "Destination already exists: " + relativeDestinationPath);
          }
          if (moving) {
            restoreOnRollback(
                root, target.toString(), source.toString(), () -> Files.move(target, source));
          }
        });
  }

  public static void restoreOnRollback(
      Path root, String stored, String original, StorageQuotaLock.Write restore) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    // Undo chained moves in reverse order, before releasing the storage locks.
    int order =
        Ordered.LOWEST_PRECEDENCE - TransactionSynchronizationManager.getSynchronizations().size();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          private boolean commitPhaseStarted;

          @Override
          public int getOrder() {
            return order;
          }

          @Override
          public void beforeCommit(boolean readOnly) {
            commitPhaseStarted = true;
          }

          @Override
          public void afterCompletion(int status) {
            // Spring also reports STATUS_UNKNOWN when rollback fails before any commit attempt.
            if (status == STATUS_UNKNOWN && commitPhaseStarted) {
              log.warn("Unknown transaction outcome for move from {} to {}", original, stored);
            } else if (status == STATUS_ROLLED_BACK || status == STATUS_UNKNOWN) {
              try {
                StorageQuotaLock.withLock(root, restore);
              } catch (IOException | RuntimeException e) {
                log.error("Failed to restore {} to {} after rollback", stored, original, e);
              }
            }
          }
        });
  }

  /**
   * Writes {@code content} to {@code target} so that the target is never left half-written. The
   * bytes go to a temporary file in the same directory first, and only once that file is complete
   * does it replace the target, with a single atomic move. If reading {@code content} or writing
   * fails part-way, the target keeps its previous content (or still does not exist) and the
   * temporary file is removed.
   *
   * <p>The caller is responsible for validating {@code target} and for serialising concurrent
   * writers to it. If the target already exists as a regular file, its POSIX permissions are
   * carried over to the replacement. The temporary file is created next to the target so the move
   * never crosses a filesystem boundary.
   *
   * @param target the file to create or replace; its parent directory must exist
   * @param content the new content; not closed by this method
   * @throws IOException if the content cannot be read or the file cannot be written
   */
  public static void replaceAtomically(Path target, InputStream content) throws IOException {
    Path directory = target.toAbsolutePath().getParent();
    // A fixed-length name, so a long target file name cannot push the temporary name past the
    // filesystem's limit. createFile (unlike createTempFile) keeps the default permissions.
    Path temp = Files.createFile(directory.resolve(".cloudpage-" + UUID.randomUUID() + ".tmp"));
    try {
      Files.copy(content, temp, StandardCopyOption.REPLACE_EXISTING);
      copyPermissions(target, temp);
      try {
        Files.move(
            temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(temp);
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private static void copyPermissions(Path from, Path to) throws IOException {
    if (!Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    PosixFileAttributeView view = Files.getFileAttributeView(to, PosixFileAttributeView.class);
    if (view == null) {
      return;
    }
    Set<PosixFilePermission> permissions =
        Files.getPosixFilePermissions(from, LinkOption.NOFOLLOW_LINKS);
    view.setPermissions(permissions);
  }

  /**
   * Ensures that adding bytes to active storage would not exceed the owner's storage quota.
   *
   * @param rootPath the root directory of the user
   * @param additionalBytes the number of bytes to add to active storage
   * @param quotaMb the storage quota in megabytes, or {@code null} for no quota
   * @throws IOException if the directory tree cannot be traversed
   * @throws StorageQuotaExceededException if the additional storage would exceed the quota
   */
  public static void validateStorageSizeWithinQuota(
      String rootPath, long additionalBytes, Long quotaMb) throws IOException {
    if (quotaMb == null) {
      return;
    }

    long currentSize = calculateDirectorySize(Paths.get(rootPath));
    long quotaBytes = storageQuotaBytes(quotaMb);
    long projectedSize = Math.addExact(currentSize, additionalBytes);
    if (projectedSize > quotaBytes) {
      throw new StorageQuotaExceededException(
          "Storage limit of " + quotaMb + " MB would be exceeded");
    }
  }

  public static long storageQuotaBytes(long quotaMb) {
    return Math.multiplyExact(quotaMb, 1024L * 1024L);
  }

  /**
   * Calculates active storage usage by recursively summing regular files outside the root's {@code
   * .trash} directory. Files whose size cannot be read are skipped.
   *
   * @param path the directory to measure
   * @return the total size in bytes of all regular files under {@code path}, or {@code 0} if the
   *     path does not exist
   * @throws IOException if the directory tree cannot be traversed
   */
  public static long calculateDirectorySize(Path path) throws IOException {
    if (!Files.exists(path)) return 0;

    // Files.walk does not traverse a symlink supplied as its starting directory.
    // Measure the same real root used by the quota lock, including root aliases.
    path = path.toRealPath();

    Path trashPath = path.resolve(TRASH_DIR);
    try (Stream<Path> paths = Files.walk(path)) {
      return paths
          .filter(p -> !p.startsWith(trashPath))
          .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
          .mapToLong(
              p -> {
                try {
                  return Files.size(p);
                } catch (IOException e) {
                  return 0;
                }
              })
          .reduce(0, Math::addExact);
    }
  }

  public static void rejectTrashPath(Path path) {
    for (Path part : path) {
      if (TRASH_DIR.equals(part.toString())) {
        throw new InvalidPathException("Trash files and folders cannot be accessed directly");
      }
    }
  }
}
