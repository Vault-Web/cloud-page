package cloudpage.repository;

import cloudpage.model.SecureSendEvent;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface SecureSendEventRepository extends JpaRepository<SecureSendEvent, Long> {
  List<SecureSendEvent> findTop40ByShareIdAndOccurredAtAfterOrderByOccurredAtDescIdDesc(
      String shareId, Instant cutoff);

  @Modifying
  @Transactional
  @Query("delete from SecureSendEvent e where e.occurredAt < :cutoff")
  void purgeBefore(Instant cutoff);
}
