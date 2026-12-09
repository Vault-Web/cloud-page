package cloudpage.repository;

import cloudpage.model.SecureSend;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface SecureSendRepository extends JpaRepository<SecureSend, String> {

  List<SecureSend> findByOwnerIdOrderByCreatedAtDesc(String ownerId);

  Optional<SecureSend> findByIdAndOwnerId(String id, String ownerId);

  Optional<SecureSend> findByTokenHash(String tokenHash);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from SecureSend s where s.tokenHash = :tokenHash")
  Optional<SecureSend> lockByTokenHash(String tokenHash);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from SecureSend s where s.id = :id and s.ownerId = :ownerId")
  Optional<SecureSend> lockByIdAndOwnerId(String id, String ownerId);

  @Modifying
  @Transactional
  @Query(
      "update SecureSend s set s.lastAccessedAt = :time where s.id = :id "
          + "and (s.lastAccessedAt is null or s.lastAccessedAt < :time)")
  void recordAccess(String id, Instant time);

  void deleteByExpiresAtBefore(Instant cutoff);
}
