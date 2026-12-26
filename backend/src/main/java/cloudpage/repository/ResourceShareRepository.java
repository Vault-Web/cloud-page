package cloudpage.repository;

import cloudpage.model.ResourceShare;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface ResourceShareRepository extends JpaRepository<ResourceShare, String> {

  @Query(
      """
      select count(s) > 0 from ResourceShare s
      where s.ownerId = :ownerId and s.revokedAt is null
      and (s.relativePath = :target or locate(:prefix, s.relativePath) = 1)
      """)
  boolean hasGrantAtOrBelow(String ownerId, String target, String prefix);

  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      """
      update ResourceShare s set
        s.displayName = case when s.relativePath = :source then :name else s.displayName end,
        s.relativePath = concat(:target, substring(s.relativePath, length(:source) + 1))
      where s.ownerId = :ownerId and s.revokedAt is null
      and (s.relativePath = :source or locate(:prefix, s.relativePath) = 1)
      """)
  void movePaths(String ownerId, String source, String prefix, String target, String name);

  List<ResourceShare> findByOwnerIdOrderByCreatedAtDesc(String ownerId);

  List<ResourceShare> findByRecipientIdAndRevokedAtIsNullOrderByCreatedAtDesc(String recipientId);

  Optional<ResourceShare> findByIdAndOwnerId(String id, String ownerId);

  Optional<ResourceShare> findByIdAndRecipientIdAndRevokedAtIsNull(String id, String recipientId);

  Optional<ResourceShare> findByOwnerIdAndRecipientIdAndRelativePathAndRevokedAtIsNull(
      String ownerId, String recipientId, String relativePath);
}
