package cloudpage.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(indexes = @Index(columnList = "share_id, occurred_at"))
public class SecureSendEvent {
  public enum Action {
    OPENED,
    DOWNLOADED,
    UPLOADED,
    FOLDER_CREATED,
    RENAMED,
    REPLACED,
    DELETED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "share_id")
  @OnDelete(action = OnDeleteAction.CASCADE)
  private SecureSend share;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private Action action;

  private String fileName;

  @Column(name = "occurred_at", nullable = false)
  private Instant occurredAt;

  public SecureSendEvent(SecureSend share, Action action, String fileName, Instant occurredAt) {
    this.share = share;
    this.action = action;
    this.fileName = fileName;
    this.occurredAt = occurredAt;
  }
}
