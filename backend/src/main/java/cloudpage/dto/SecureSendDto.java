package cloudpage.dto;

import cloudpage.model.GuestPermission;
import cloudpage.model.SecureSendMode;
import cloudpage.model.SharedResourceType;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SecureSendDto {

  private String id;
  private String url;
  private String fileName;
  private SharedResourceType resourceType;
  private Instant createdAt;
  private Instant expiresAt;
  private boolean passwordProtected;
  private boolean revoked;
  private boolean requiresNewLink;
  private Instant lastAccessedAt;
  private SecureSendMode mode;
  private List<GuestPermission> permissions;

  public SecureSendDto(
      String id,
      String url,
      String fileName,
      SharedResourceType resourceType,
      Instant createdAt,
      Instant expiresAt,
      boolean passwordProtected,
      boolean revoked,
      boolean requiresNewLink,
      Instant lastAccessedAt) {
    this(
        id,
        url,
        fileName,
        resourceType,
        createdAt,
        expiresAt,
        passwordProtected,
        revoked,
        requiresNewLink,
        lastAccessedAt,
        SecureSendMode.READ_ONLY,
        List.of(GuestPermission.VIEW, GuestPermission.DOWNLOAD));
  }
}
