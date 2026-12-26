package cloudpage.util;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Serializes active-storage quota checks, reads and writes per real user root in this JVM. */
public final class StorageQuotaLock {
  private static final ConcurrentHashMap<Path, Entry> LOCKS = new ConcurrentHashMap<>();

  private StorageQuotaLock() {}

  private static final class Entry {
    private final ReentrantLock lock = new ReentrantLock();
    private int users;
  }

  @FunctionalInterface
  public interface Write {
    void run() throws IOException;
  }

  @FunctionalInterface
  public interface Operation<T> {
    T run() throws IOException;
  }

  public static void withLock(Path root, Write write) throws IOException {
    withLockResult(
        root,
        () -> {
          write.run();
          return null;
        });
  }

  /** Includes waiters in the reference count so cleanup never creates two locks for one root. */
  public static <T> T withLockResult(Path root, Operation<T> operation) throws IOException {
    Path key = root.toRealPath();
    Entry entry = acquire(key);
    try {
      return operation.run();
    } finally {
      release(key, entry);
    }
  }

  /** Keep both names reserved until the path updates commit or the move has been undone. */
  static void withMoveLock(Path root, Write move) throws IOException {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      withLock(root, move);
      return;
    }
    Path key = root.toRealPath();
    Entry entry = acquire(key);
    try {
      move.run();
    } finally {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
              release(key, entry);
            }
          });
    }
  }

  private static Entry acquire(Path key) {
    Entry entry =
        LOCKS.compute(
            key,
            (ignored, existing) -> {
              Entry current = existing == null ? new Entry() : existing;
              current.users++;
              return current;
            });
    entry.lock.lock();
    return entry;
  }

  private static void release(Path key, Entry entry) {
    entry.lock.unlock();
    LOCKS.compute(key, (ignored, current) -> --current.users == 0 ? null : current);
  }
}
